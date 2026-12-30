# libctune

C++20 共享空间音频引擎，通过 [`include/ctune_api.h`](include/ctune_api.h) 暴露纯 C ABI。Studio 直接调用该接口；Android 经 C JNI 桥接；iOS 使用 Swift Bridging Header。业务网络与 UI 不属于核心库职责。

## 目录结构

| 路径 | 职责 |
| --- | --- |
| `include/ctune_api.h` | 唯一公开 API：实例生命周期、场景/包检查与加载、环境/同伴更新、播放状态、WAV 渲染。 |
| `src/ctune_api.cpp` | C API 到内部 C++ 实现的桥接。 |
| `src/scheduler/` | JSON 解析、场景与包校验、空间/节拍调度和线程间消息缓冲。 |
| `src/audio/` | 音频设备抽象、miniaudio 解码/输出、Android Oboe 后端、离线 bounce。 |
| `src/astro/` | 本地太阳位置与晨昏状态计算。 |
| `tests/` | 场景、作品包、天文和调度相关的原生测试源码。 |

## 生命周期概览

1. 创建不透明的 `ctune_engine_t` 实例。
2. 在音频输出前检查或加载 JSON 场景，或检查并加载 `.ctune` 包；文件型分轨资源由调用方提供本地资源路径。
3. 根据定位、时间和天气向引擎更新环境状态；双人会话可更新或清除同伴状态。
4. 启动设备播放，或由宿主按接口约定提供渲染缓冲区；读取播放状态和错误信息。
5. 停止设备/渲染调用后，可重置或销毁实例。具体线程约束、返回值、错误码和调用前置条件以 C 头文件注释为准。

引擎不负责获取定位、请求天气、管理用户身份或访问后端。坐标使用 WGS-84；时间戳为 UTC Unix 毫秒；距离使用米。

## 构建选项与测试源码

CMake 入口为本目录的 `CMakeLists.txt`，可用选项：

| 选项 | 默认值 | 说明 |
| --- | --- | --- |
| `CTUNE_WITH_MINIAUDIO` | `ON` | miniaudio 解码/设备实现。 |
| `CTUNE_WITH_OBOE` | `OFF` | Android Oboe 设备后端；由 Android 工程按平台设置。 |
| `CTUNE_BUILD_TESTS` | `OFF` | 原生测试目标。 |

## 本地构建与测试

在仓库根目录执行。默认启用 miniaudio，首次配置会下载该依赖；设置 `CTUNE_BUILD_TESTS=ON` 会生成核心测试目标。

```sh
cmake -S core/libctune -B /tmp/chartune-libctune-build -DCTUNE_BUILD_TESTS=ON
cmake --build /tmp/chartune-libctune-build --parallel
ctest --test-dir /tmp/chartune-libctune-build --output-on-failure
```

外层平台工程对工具链和依赖的配置不同。上述命令提供 libctune 的本地构建和测试入口，本次修改未执行这些命令。音频容器/编码支持与包字段能力见[空间乐谱格式](../../docs/ctune-format.md)，不可仅凭产品规划推断解码器能力。
