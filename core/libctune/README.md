# libctune

C++20 共享空间音频引擎，通过 [`include/ctune_api.h`](include/ctune_api.h) 暴露纯 C ABI。Studio 直接调用该接口；Android 经 C JNI 桥接；iOS 使用 Swift Bridging Header。业务网络与 UI 不属于核心库职责。

## 目录结构

| 路径 | 职责 |
| --- | --- |
| `include/ctune_api.h` | 唯一公开 API：实例生命周期、场景/包检查与加载、环境/同伴更新、播放状态、偏航提示、离散触发历史快照和 WAV 渲染。 |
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

## 暂停与离线重放

行走中暂停时，在控制线程调用 `ctune_pause`，停止设备并清空待处理的定位和同伴状态。暂停会中断驻足计时和跨区间补判，保留乐段、播放位置、已触发的区域状态、待切段和主增益。暂停期间不要提交环境或同伴位置。继续时调用 `ctune_start`，启动成功后再提交新样本。外部渲染宿主需自行停下渲染回调，继续时恢复回调。

停止播放并停止宿主 render 回调后，可调用 `ctune_get_trigger_history` 读取本次实际调度接受的离散触发摘要。结果最多保存 64 条前缀，同时报告总数；每条只含 0 基小节、触发类别及动作/条件标志，不含 GPS、作品内部节点/触发器 ID 或同伴数据。连续 RTPC、未接受的动作和未实际发出的请求不计；被接受的乐段请求不代表最终已切段或听见。暂停保留这份摘要；载入/重置及 WAV bounce 会清除，故需在 bounce 前读取。该接口要求设备和宿主渲染均已停止，调用方应与其他引擎控制调用串行化。

重放日志用 `PAUSE`（5）和 `RESUME`（6）记录暂停和继续，沿用包含暂停时长的单调时间偏移。暂停区间写入等长静音，可以直接在暂停中结束。静音期间允许变更主增益和清除同伴。重复暂停、未暂停就继续、暂停期间提交定位，都会在写入 WAV 前返回参数错误。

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
