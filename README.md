# ZKTeco 指纹本地中间件

在客户端工作站上运行的独立Java应用，连接ZKTeco指纹读卡器，提供HTTP接口供浏览器调用。

## 前置条件

1. **ZKTeco指纹读卡器** 通过USB连接到本机
2. **ZKTeco驱动** 已安装（默认路径：`C:\Program Files (x86)\FPSensor`）
   - 驱动安装时会自动将 `libzkfp.dll` 注册到 `C:\Windows\System32\`
   - JNI桥接库无需手动配置
3. **JDK 8+** 已安装

## 启动方式

**双击 `start.bat` 即可启动**

启动后访问 http://localhost:8800/status 检查状态

## HTTP接口

| 方法 | 路径 | 说明 |
|------|------|------|
| GET  | /status | 检查中间件和设备状态 |
| GET  | /capture | 采集一次指纹，返回Base64模板 |
| POST | /merge | 合并3次采集模板为注册模板 |
| POST | /match | 1:1比对（任一匹配即通过） |

## 文件说明

```
D:\FingerprintMiddleware\
  ├── start.bat                    启动脚本（双击运行）
  ├── README.md                    说明文档
  ├── lib/
  │   ├── ZKFingerReader.jar       ZKTeco Java SDK
  │   └── fastjson-1.2.2.jar       JSON库
  └── src/
      └── FingerprintMiddleware.java  中间件源码
```

## DLL加载机制

SDK通过 `System.loadLibrary("libzkfp")` 加载JNI原生库。
驱动安装时已将以下DLL注册到系统目录：

- `C:\Windows\System32\libzkfp.dll` — JNI桥接库（核心）
- `C:\Windows\System32\zkfinger10.dll` — 指纹算法库
- `C:\Windows\System32\ZKFPCap.dll` — 指纹采集库
- `C:\Windows\System32\zkfpslibLow.dll` — 传感器底层库

无需手动复制DLL，驱动安装包已自动处理。