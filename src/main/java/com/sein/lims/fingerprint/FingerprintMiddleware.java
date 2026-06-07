package com.sein.lims.fingerprint;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;

import com.alibaba.fastjson.JSON;
import com.zkteco.biometric.FingerprintSensorErrorCode;
import com.zkteco.biometric.FingerprintSensorEx;

/**
 * ZKTeco指纹本地中间件 - 纯Java应用（无Spring Boot）
 *
 * 录入流程（与Demo OnExtractOK完全一致）：
 *   1. POST /enroll/start → 进入录入模式（enrollMode=true, enrollIdx=0）
 *   2. GET  /capture      → 轮询采集，中间件自动执行：
 *      - DBIdentify 防重复录入
 *      - DBMatch 比对前后两次是否同一手指（不一致则rejected，不前进）
 *      - 第3次一致时自动 DBMerge，返回 completed + mergedTemplate
 *   3. POST /enroll/cancel → 取消录入
 *
 * 其他接口：
 *   GET  /status   → 检查中间件和设备状态（含enrollMode/enrollIdx）
 *   GET  /capture  → 非录入模式下为普通采集
 *   POST /merge    → 保留，但录入流程不再需要（中间件自动合并）
 *   POST /match    → 1:1比对（用于验证流程）
 *
 * @author Sein
 */
public class FingerprintMiddleware {

    private static final int PORT = Integer.parseInt(System.getProperty("middleware.port", "8800"));
    private static final int MATCH_THRESHOLD = 50;

    // ========== 录入结果常量 ==========
    private static final int ENROLL_NONE = 0;
    private static final int ENROLL_ACCEPTED = 1;
    private static final int ENROLL_REJECTED = 2;
    private static final int ENROLL_DUPLICATE = 3;
    private static final int ENROLL_COMPLETED = 4;
    private static final int ENROLL_MERGE_FAILED = 5;  // 3次采集一致但DBMerge失败

    // ========== 设备状态（与Demo一致的成员变量模式） ==========
    private static volatile boolean initialized = false;
    private static volatile long deviceHandle = 0;
    private static volatile long dbHandle = 0;
    private static volatile boolean deviceOpened = false;

    // ========== 互斥锁：所有native调用串行化（与Demo单线程等效） ==========
    private static final Object DEVICE_LOCK = new Object();

    // ========== 缓冲区（与Demo一致：先获取分辨率，再动态分配imgBuffer） ==========
    private static volatile int fpWidth = 0;
    private static volatile int fpHeight = 0;
    private static byte[] imgBuffer = null;
    private static final byte[] templateBuffer = new byte[2048];
    private static final int[] templateLen = new int[1];

    // ========== 录入状态（对应Demo的 bRegister, enroll_idx, regtemparray） ==========
    private static volatile boolean enrollMode = false;           // ← Demo bRegister
    private static volatile int enrollIdx = 0;                    // ← Demo enroll_idx
    private static final byte[][] regTemplates = new byte[3][2048]; // ← Demo regtemparray

    // ========== 采集线程 ==========
    private static CaptureThread captureThread = null;

    // ========== 采集结果（原子读取对象，替代分散的volatile变量） ==========
    private static volatile CaptureResult lastCaptureResult = null;

    /**
     * 采集结果快照 - 保证HTTP handler读取时所有字段一致
     */
    private static class CaptureResult {
        final String template;         // Base64模板（采集成功时非null）
        final int captureResult;       // 0=成功, -8=无手指, -12=忙碌, 其他错误
        final long captureTime;
        final int enrollResult;        // ENROLL_NONE/ACCEPTED/REJECTED/DUPLICATE/COMPLETED
        final int enrollIdx;           // 当前已接受采集次数(1-3)，仅录入模式有意义
        final String mergedTemplate;   // 仅 ENROLL_COMPLETED 时非null

        CaptureResult(String template, int captureResult, long captureTime,
                      int enrollResult, int enrollIdx, String mergedTemplate) {
            this.template = template;
            this.captureResult = captureResult;
            this.captureTime = captureTime;
            this.enrollResult = enrollResult;
            this.enrollIdx = enrollIdx;
            this.mergedTemplate = mergedTemplate;
        }
    }

    private static String enrollResultToString(int code) {
        switch (code) {
            case ENROLL_ACCEPTED: return "accepted";
            case ENROLL_REJECTED: return "rejected";
            case ENROLL_DUPLICATE: return "duplicate";
            case ENROLL_COMPLETED: return "completed";
            case ENROLL_MERGE_FAILED: return "mergeFailed";
            default: return "none";
        }
    }

    public static void main(String[] args) {
        System.out.println("=== ZKTeco 指纹本地中间件 ===");
        System.out.println("端口: " + PORT);
        System.out.println("正在初始化SDK...");

        if (!initSDK()) {
            System.err.println("SDK初始化失败！请确认：");
            System.err.println("  1. libzkfp.dll 已安装到系统路径");
            System.err.println("  2. ZKTeco驱动已正确安装");
            try { System.in.read(); } catch (IOException e) {}
            System.exit(1);
        }

        System.out.println("正在打开指纹设备...");
        if (!openDevice()) {
            System.err.println("指纹设备打开失败！中间件将继续运行，但指纹功能不可用");
        } else {
            startCaptureThread();
        }

        Runtime.getRuntime().addShutdownHook(new Thread(() -> {
            System.out.println("\n正在关闭...");
            stopCaptureThread();
            terminateSDK();
        }));

        System.out.println("正在启动HTTP服务，端口: " + PORT);
        startHttpServer();
    }

    // ========== SDK管理 ==========

    private static boolean initSDK() {
        synchronized (DEVICE_LOCK) {
            int ret = FingerprintSensorEx.Init();
            if (ret == FingerprintSensorErrorCode.ZKFP_ERR_OK
                    || ret == FingerprintSensorErrorCode.ERROR_SUCCESS
                    || ret == FingerprintSensorErrorCode.ZKFP_ERR_ALREADY_INIT) {
                initialized = true;
                System.out.println("SDK初始化成功");
                return true;
            }
            System.err.println("SDK初始化失败，错误码: " + ret);
            return false;
        }
    }

    private static boolean openDevice() {
        synchronized (DEVICE_LOCK) {
            int count = FingerprintSensorEx.GetDeviceCount();
            System.out.println("检测到指纹设备数量: " + count);
            if (count <= 0) return false;

            deviceHandle = FingerprintSensorEx.OpenDevice(0);
            if (deviceHandle != 0) {
                deviceOpened = true;
                System.out.println("设备打开成功，句柄: " + deviceHandle);

                // 与Demo一致：先OpenDevice → 再DBInit
                dbHandle = FingerprintSensorEx.DBInit();
                if (dbHandle == 0) {
                    System.err.println("DBInit失败！");
                    FingerprintSensorEx.CloseDevice(deviceHandle);
                    deviceHandle = 0;
                    deviceOpened = false;
                    return false;
                }
                System.out.println("DBInit成功，dbHandle: " + dbHandle);

                // 不调用 SetParameters(2002) —— Demo中该行被注释掉

                byte[] paramValue = new byte[4];
                int[] size = new int[1];

                size[0] = 4;
                FingerprintSensorEx.GetParameters(deviceHandle, 1, paramValue, size);
                fpWidth = byteArrayToInt(paramValue);

                size[0] = 4;
                FingerprintSensorEx.GetParameters(deviceHandle, 2, paramValue, size);
                fpHeight = byteArrayToInt(paramValue);

                System.out.println("设备分辨率: " + fpWidth + " x " + fpHeight);
                imgBuffer = new byte[fpWidth * fpHeight];

                return true;
            }
            System.err.println("设备打开失败，OpenDevice返回: " + deviceHandle);
            return false;
        }
    }

    private static int byteArrayToInt(byte[] bytes) {
        int number = 0;
        if (bytes != null && bytes.length >= 4) {
            number |= (0xff & bytes[0]);
            number |= ((bytes[1] << 8) & 0xFF00);
            number |= ((bytes[2] << 16) & 0xFF0000);
            number |= ((bytes[3] << 24) & 0xFF000000);
        }
        return number;
    }

    /** 释放顺序与Demo FreeSensor()一致：DBFree → CloseDevice → Terminate */
    private static void terminateSDK() {
        synchronized (DEVICE_LOCK) {
            if (dbHandle != 0) {
                FingerprintSensorEx.DBFree(dbHandle);
                dbHandle = 0;
                System.out.println("DB已释放");
            }
            if (deviceOpened && deviceHandle != 0) {
                FingerprintSensorEx.CloseDevice(deviceHandle);
                deviceOpened = false;
                deviceHandle = 0;
                System.out.println("设备已关闭");
            }
            if (initialized) {
                FingerprintSensorEx.Terminate();
                initialized = false;
                System.out.println("SDK已释放");
            }
        }
    }

    // ========== 采集线程 ==========

    private static void startCaptureThread() {
        if (captureThread != null && captureThread.isRunning()) {
            System.out.println("采集线程已在运行");
            return;
        }
        captureThread = new CaptureThread();
        captureThread.setName("Fingerprint-Capture");
        captureThread.start();
        System.out.println("采集线程已启动");
    }

    private static void stopCaptureThread() {
        if (captureThread != null) {
            captureThread.stopRunning();
            try {
                captureThread.join(3000);
            } catch (InterruptedException e) {
                // ignore
            }
            captureThread = null;
            System.out.println("采集线程已停止");
        }
    }

    /**
     * 后台采集线程 - 完整复刻Demo OnExtractOK录入逻辑
     * 当 enrollMode==true 时，自动执行 DBIdentify/DBMatch/DBMerge
     */
    private static class CaptureThread extends Thread {
        private volatile boolean running = true;

        public boolean isRunning() {
            return running && this.isAlive();
        }

        public void stopRunning() {
            running = false;
        }

        @Override
        public void run() {
            System.out.println("[采集线程] 开始轮询指纹设备...");
            while (running) {
                synchronized (DEVICE_LOCK) {
                    if (!deviceOpened) break;

                    // ★ 保护：不要覆盖前端还没读走的 completed/mergeFailed 结果
                    CaptureResult prev = lastCaptureResult;
                    if (prev != null
                            && (prev.enrollResult == ENROLL_COMPLETED || prev.enrollResult == ENROLL_MERGE_FAILED)) {
                        // 前端还没来取关键结果，跳过本轮采集
                    } else {

                    templateLen[0] = 2048;
                    int ret = FingerprintSensorEx.AcquireFingerprint(
                            deviceHandle, imgBuffer, templateBuffer, templateLen);

                    if (ret == FingerprintSensorErrorCode.ZKFP_ERR_OK
                            || ret == FingerprintSensorErrorCode.ERROR_SUCCESS) {
                        String currentTemplate = FingerprintSensorEx.BlobToBase64(templateBuffer, templateLen[0]);
                        long now = System.currentTimeMillis();
                        System.out.println("[采集线程] 成功，模板长度: " + templateLen[0]);

                        int er = ENROLL_NONE;
                        int ei = enrollIdx;
                        String mt = null;

                        // ===== 录入模式逻辑（与Demo OnExtractOK完全一致） =====
                        if (enrollMode) {
                            // Step 1: DBIdentify 防重复录入
                            int[] fid = new int[1];
                            int[] score = new int[1];
                            int identifyRet = FingerprintSensorEx.DBIdentify(dbHandle, templateBuffer, fid, score);
                            if (identifyRet == 0) {
                                System.out.println("[采集线程] DBIdentify: 指纹已录入(fid=" + fid[0] + "), 取消录入");
                                enrollMode = false;
                                enrollIdx = 0;
                                er = ENROLL_DUPLICATE;
                                ei = 0;
                                // ★ 不用continue！设置结果后正常走到 sleep
                            } else {
                                // Step 2: 如果 enrollIdx>0，DBMatch与前一次比对
                                if (enrollIdx > 0) {
                                    int matchScore = FingerprintSensorEx.DBMatch(dbHandle, regTemplates[enrollIdx - 1], templateBuffer);
                                    if (matchScore <= 0) {
                                        // 不是同一手指 → 拒绝，enrollIdx不前进
                                        System.out.println("[采集线程] DBMatch: 非同一手指(score=" + matchScore + ")");
                                        er = ENROLL_REJECTED;
                                        // ★ 不用continue！设置结果后正常走到 sleep
                                    }
                                }

                                // ★ 只有未被 Step1/Step2 拒绝时才执行 Step3/Step4
                                if (er == ENROLL_NONE) {
                                    // Step 3: 存入 regTemplates, enrollIdx++
                                    System.arraycopy(templateBuffer, 0, regTemplates[enrollIdx], 0, 2048);
                                    enrollIdx++;
                                    ei = enrollIdx;
                                    er = ENROLL_ACCEPTED;
                                    System.out.println("[采集线程] 录入采集 " + enrollIdx + "/3 已接受");

                                    // Step 4: enrollIdx==3 → DBMerge
                                    if (enrollIdx == 3) {
                                        int[] mergedLen = new int[1];
                                        mergedLen[0] = 2048;
                                        byte[] mergedBuf = new byte[2048];
                                        int mergeRet = FingerprintSensorEx.DBMerge(dbHandle,
                                                regTemplates[0], regTemplates[1], regTemplates[2], mergedBuf, mergedLen);

                                        if (mergeRet == FingerprintSensorErrorCode.ZKFP_ERR_OK
                                                || mergeRet == FingerprintSensorErrorCode.ERROR_SUCCESS) {
                                            mt = FingerprintSensorEx.BlobToBase64(mergedBuf, mergedLen[0]);
                                            er = ENROLL_COMPLETED;
                                            System.out.println("[采集线程] 录入完成，合并模板长度: " + mergedLen[0]);
                                        } else {
                                            // ★ Bug修复：DBMerge失败时设为 MERGE_FAILED，而非保留 ACCEPTED
                                            System.err.println("[采集线程] DBMerge失败, 错误码: " + mergeRet);
                                            er = ENROLL_MERGE_FAILED;
                                        }
                                        // 无论合并成功与否，退出录入模式
                                        enrollMode = false;
                                        enrollIdx = 0;
                                    }
                                }
                            }
                        }
                        // ===== 录入模式逻辑结束 =====

                        lastCaptureResult = new CaptureResult(currentTemplate, 0, now, er, ei, mt);

                    } else {
                        // 采集失败（-8=无手指, -12=忙碌）
                        if (ret != -8 && ret != -12) {
                            System.err.println("[采集线程] 错误码: " + ret);
                        }
                        lastCaptureResult = new CaptureResult(null, ret, System.currentTimeMillis(), ENROLL_NONE, 0, null);
                    }

                    } // end of "else" (not protecting completed/mergeFailed result)
                }
                // ★ 500ms间隔必须始终执行（去掉所有continue后才有效）
                try {
                    Thread.sleep(500);
                } catch (InterruptedException e) {
                    break;
                }
            }
            System.out.println("[采集线程] 已退出");
        }
    }

    // ========== HTTP服务 ==========

    private static void startHttpServer() {
        try {
            com.sun.net.httpserver.HttpServer server = com.sun.net.httpserver.HttpServer.create(
                new InetSocketAddress("127.0.0.1", PORT), 0);

            server.createContext("/status", FingerprintMiddleware::handleStatus);
            server.createContext("/capture", FingerprintMiddleware::handleCapture);
            server.createContext("/enroll/start", FingerprintMiddleware::handleEnrollStart);
            server.createContext("/enroll/cancel", FingerprintMiddleware::handleEnrollCancel);
            server.createContext("/merge", FingerprintMiddleware::handleMerge);
            server.createContext("/match", FingerprintMiddleware::handleMatch);

            server.setExecutor(Executors.newFixedThreadPool(4));
            server.start();

            System.out.println("HTTP服务已启动");
            System.out.println("  http://localhost:" + PORT + "/status 检查状态");
            System.out.println("  /enroll/start  开始录入（中间件自动DBIdentify/DBMatch/DBMerge）");
            System.out.println("  /capture       轮询采集结果（含录入状态enrollResult/enrollIdx）");
            System.out.println("  /enroll/cancel 取消录入");
            System.out.println("  /merge         合并3个模板（保留，但录入流程不再需要）");
            System.out.println("  /match         1:1比对（用于验证流程）");
            System.out.println("  按 Ctrl+C 退出");
            System.out.println("========================================");

            Thread.currentThread().join();

        } catch (IOException e) {
            System.err.println("HTTP服务启动失败: " + e.getMessage());
        } catch (InterruptedException e) {
            // 正常退出
        }
    }

    /**
     * CORS OPTIONS 预检拦截 - 必须在每个handler的第一行调用！
     * 浏览器跨域POST请求会先发OPTIONS预检，如果在这里不直接返回，
     * 业务逻辑就会被执行，导致OPTIONS请求被当作真正的POST处理。
     * 返回 true 表示已处理OPTIONS，handler应直接return。
     */
    private static boolean handleCorsOptions(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if ("OPTIONS".equals(exchange.getRequestMethod())) {
            exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
            exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
            exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
            exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");
            exchange.sendResponseHeaders(204, -1);
            exchange.getResponseBody().close();
            return true;
        }
        return false;
    }

    private static void sendJson(com.sun.net.httpserver.HttpExchange exchange, Map<String, Object> result) throws IOException {
        exchange.getResponseHeaders().set("Content-Type", "application/json;charset=UTF-8");
        exchange.getResponseHeaders().set("Access-Control-Allow-Origin", "*");
        exchange.getResponseHeaders().set("Access-Control-Allow-Methods", "GET, POST, OPTIONS");
        exchange.getResponseHeaders().set("Access-Control-Allow-Headers", "Content-Type");

        String json = JSON.toJSONString(result);
        byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(200, bytes.length);
        OutputStream os = exchange.getResponseBody();
        os.write(bytes);
        os.close();
    }

    private static String readBody(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        InputStream is = exchange.getRequestBody();
        StringBuilder sb = new StringBuilder();
        byte[] buf = new byte[4096];
        int len;
        while ((len = is.read(buf)) != -1) {
            sb.append(new String(buf, 0, len, StandardCharsets.UTF_8));
        }
        is.close();
        return sb.toString();
    }

    // ========== 接口实现 ==========

    /** GET /status */
    private static void handleStatus(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        Map<String, Object> result = new HashMap<>();
        result.put("status", 200);
        result.put("sdkInitialized", initialized);
        result.put("deviceConnected", deviceOpened);
        result.put("captureThreadRunning", captureThread != null && captureThread.isRunning());
        result.put("enrollMode", enrollMode);
        result.put("enrollIdx", enrollIdx);
        result.put("port", PORT);
        sendJson(exchange, result);
    }

    /**
     * GET /capture - 读取最近一次采集结果
     * 录入模式下自动包含 enrollResult/enrollIdx/mergedTemplate
     * 前端收到-8时应延迟1秒后再次调用
     */
    private static void handleCapture(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        Map<String, Object> result = new HashMap<>();

        if (!deviceOpened) {
            result.put("status", -1);
            result.put("msg", "指纹设备未连接");
            sendJson(exchange, result);
            return;
        }

        if (captureThread == null || !captureThread.isRunning()) {
            result.put("status", -1);
            result.put("msg", "采集线程未运行");
            sendJson(exchange, result);
            return;
        }

        // 原子读取采集结果
        CaptureResult cr = lastCaptureResult;
        if (cr == null) {
            result.put("status", -8);
            result.put("msg", "无手指按压，请稍后重试");
            sendJson(exchange, result);
            return;
        }

        if (cr.captureResult == 0 && cr.template != null) {
            result.put("status", 200);
            result.put("template", cr.template);
            result.put("captureTime", cr.captureTime);

            // 录入信息
            if (cr.enrollResult != ENROLL_NONE) {
                result.put("enrollResult", enrollResultToString(cr.enrollResult));
                result.put("enrollIdx", cr.enrollIdx);
            }
            if (cr.enrollResult == ENROLL_COMPLETED && cr.mergedTemplate != null) {
                result.put("mergedTemplate", cr.mergedTemplate);
            }

            // 取完清空
            lastCaptureResult = null;
            System.out.println("[HTTP/capture] 返回成功, enrollResult=" + enrollResultToString(cr.enrollResult));

        } else {
            result.put("status", cr.captureResult);
            if (cr.captureResult == -8) {
                result.put("msg", "无手指按压，请稍后重试");
            } else if (cr.captureResult == -12) {
                result.put("msg", "设备忙碌，请稍后重试");
            } else {
                result.put("msg", "指纹采集失败，错误码: " + cr.captureResult);
            }
            // 取完清空（即使是错误结果也清空，防止前端重复读到同一个错误）
            lastCaptureResult = null;
        }

        sendJson(exchange, result);
    }

    /** POST /enroll/start - 进入录入模式 */
    private static void handleEnrollStart(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (handleCorsOptions(exchange)) return; // ★ CORS预检必须第一行
        Map<String, Object> result = new HashMap<>();

        if (!deviceOpened) {
            result.put("status", -1);
            result.put("msg", "指纹设备未连接");
            sendJson(exchange, result);
            return;
        }

        synchronized (DEVICE_LOCK) {
            if (enrollMode) {
                result.put("status", -1);
                result.put("msg", "已在录入模式中，请先取消当前录入");
                sendJson(exchange, result);
                return;
            }

            enrollMode = true;
            enrollIdx = 0;
            lastCaptureResult = null; // 清空旧的采集结果

            // 可选：加载已有的指纹模板到本地DB，用于DBIdentify防重复检测
            String body = readBody(exchange);
            if (body != null && !body.isEmpty()) {
                try {
                    Map<String, Object> params = JSON.parseObject(body, Map.class);
                    @SuppressWarnings("unchecked")
                    List<String> existingTemplates = (List<String>) params.get("existingTemplates");
                    if (existingTemplates != null) {
                        int count = 0;
                        for (String tpl : existingTemplates) {
                            if (tpl != null && !tpl.isEmpty()) {
                                byte[] buf = new byte[2048];
                                FingerprintSensorEx.Base64ToBlob(tpl, buf, 2048);
                                int addRet = FingerprintSensorEx.DBAdd(dbHandle, count + 1, buf);
                                if (addRet == 0) count++;
                            }
                        }
                        System.out.println("[HTTP/enroll/start] 已加载 " + count + " 个已存模板到本地DB");
                    }
                } catch (Exception e) {
                    System.err.println("[HTTP/enroll/start] 解析请求体异常: " + e.getMessage());
                }
            }

            System.out.println("[HTTP/enroll/start] 进入录入模式");
        }

        result.put("status", 200);
        result.put("msg", "已进入录入模式，请按压指纹3次");
        sendJson(exchange, result);
    }

    /** POST /enroll/cancel - 取消录入模式 */
    private static void handleEnrollCancel(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (handleCorsOptions(exchange)) return; // ★ CORS预检必须第一行
        Map<String, Object> result = new HashMap<>();

        synchronized (DEVICE_LOCK) {
            enrollMode = false;
            enrollIdx = 0;
            regTemplates[0] = new byte[2048];
            regTemplates[1] = new byte[2048];
            regTemplates[2] = new byte[2048];
            lastCaptureResult = null;
            System.out.println("[HTTP/enroll/cancel] 已取消录入模式");
        }

        result.put("status", 200);
        result.put("msg", "已取消录入");
        sendJson(exchange, result);
    }

    /** POST /merge - 合并3次采集的模板（保留，但录入流程不再需要） */
    private static void handleMerge(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (handleCorsOptions(exchange)) return; // ★ CORS预检必须第一行
        Map<String, Object> result = new HashMap<>();

        String body = readBody(exchange);
        Map<String, String> params = JSON.parseObject(body, Map.class);

        String t1 = params.get("template1");
        String t2 = params.get("template2");
        String t3 = params.get("template3");

        if (t1 == null || t2 == null || t3 == null) {
            result.put("status", -1);
            result.put("msg", "需要3个模板进行合并");
            sendJson(exchange, result);
            return;
        }

        synchronized (DEVICE_LOCK) {
            byte[] temp1 = new byte[2048], temp2 = new byte[2048], temp3 = new byte[2048];
            FingerprintSensorEx.Base64ToBlob(t1, temp1, 2048);
            FingerprintSensorEx.Base64ToBlob(t2, temp2, 2048);
            FingerprintSensorEx.Base64ToBlob(t3, temp3, 2048);

            byte[] merged = new byte[2048];
            int[] mergedLen = new int[1];
            mergedLen[0] = merged.length;

            int ret = FingerprintSensorEx.DBMerge(dbHandle, temp1, temp2, temp3, merged, mergedLen);

            if (ret == FingerprintSensorErrorCode.ZKFP_ERR_OK
                    || ret == FingerprintSensorErrorCode.ERROR_SUCCESS) {
                String base64Merged = FingerprintSensorEx.BlobToBase64(merged, mergedLen[0]);
                result.put("status", 200);
                result.put("mergedTemplate", base64Merged);
                result.put("mergedLen", mergedLen[0]);
            } else {
                result.put("status", -1);
                result.put("msg", "模板合并失败，错误码: " + ret);
            }
        }

        sendJson(exchange, result);
    }

    /** POST /match - 1:1比对（用于验证流程） */
    private static void handleMatch(com.sun.net.httpserver.HttpExchange exchange) throws IOException {
        if (handleCorsOptions(exchange)) return; // ★ CORS预检必须第一行
        Map<String, Object> result = new HashMap<>();

        String body = readBody(exchange);
        Map<String, Object> params = JSON.parseObject(body, Map.class);

        String capturedBase64 = (String) params.get("capturedTemplate");
        @SuppressWarnings("unchecked")
        List<String> storedBase64List = (List<String>) params.get("storedTemplates");

        if (capturedBase64 == null || storedBase64List == null || storedBase64List.isEmpty()) {
            result.put("status", -1);
            result.put("msg", "缺少比对参数");
            sendJson(exchange, result);
            return;
        }

        synchronized (DEVICE_LOCK) {
            byte[] capturedTemplate = new byte[2048];
            FingerprintSensorEx.Base64ToBlob(capturedBase64, capturedTemplate, 2048);

            boolean matched = false;
            int bestScore = 0;
            int matchedIndex = -1;

            for (int i = 0; i < storedBase64List.size(); i++) {
                String storedBase64 = storedBase64List.get(i);
                if (storedBase64 == null || storedBase64.isEmpty()) continue;

                byte[] storedTemplate = new byte[2048];
                FingerprintSensorEx.Base64ToBlob(storedBase64, storedTemplate, 2048);

                int score = FingerprintSensorEx.DBMatch(dbHandle, capturedTemplate, storedTemplate);

                if (score > MATCH_THRESHOLD && score > bestScore) {
                    matched = true;
                    bestScore = score;
                    matchedIndex = i + 1;
                }
            }

            result.put("status", 200);
            result.put("matched", matched);
            result.put("score", bestScore);
            result.put("matchedIndex", matchedIndex);
            result.put("threshold", MATCH_THRESHOLD);

            System.out.println(matched ?
                "[HTTP/match] 匹配指纹" + matchedIndex + ", 分数: " + bestScore :
                "[HTTP/match] 无匹配");
        }

        sendJson(exchange, result);
    }
}