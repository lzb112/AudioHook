
这份设计文档旨在为你提供通过 Xposed/Hook 机制修改系统音频焦点行为的完整技术方案。

---

# 基于 Xposed Hook 的音频焦点劫持方案设计文档

## 1. 项目概述

### 1.1 项目背景
Android 系统遵循音频焦点机制，当高优先级声音（如通知、导航语音）播放时，系统会强制降低或暂停低优先级声音（如音乐、视频）。ColorOS 系统未提供类似 MIUI 的“多声音/独立音量”开关，导致通知声响起时媒体音量骤降。

### 1.2 项目目标
通过 Hook 系统进程 `system_server` 中的 `AudioService`，拦截特定类型的音频焦点请求，实现通知声音与媒体声音并发播放且互不干扰（即“无视音频焦点”）。

### 1.3 技术路线
利用 Xposed/LSPosed 框架，Hook `com.android.server.audio.AudioService`，在通知类音频请求焦点时，直接返回“获取成功”但**不执行**实际的焦点调度逻辑，从而欺骗系统，使媒体应用无法感知到焦点丢失，保持原有音量播放。

---

## 2. 系统架构与原理

### 2.1 Android 音频焦点机制简析
*   **请求者**：需要播放声音的 App。
*   **仲裁者**：`AudioService`（运行于 `system_server` 进程）。
*   **持有者**：当前正在播放声音的 App。
*   **流程**：
    1.  请求者调用 `AudioManager.requestAudioFocus()`。
    2.  请求通过 Binder IPC 传递到 `system_server` 的 `AudioService`。
    3.  `AudioService` 内部计算焦点策略。
    4.  `AudioService` 通知当前持有者（媒体 App）失去焦点。
    5.  持有者收到回调，降低音量或暂停。

### 2.2 干预点
本方案干预的是 **步骤 3 和 步骤 4**。在 `AudioService` 处理请求时，拦截请求，使其认为焦点已授予，但阻止其向媒体 App 发送“失去焦点”的通知。

---

## 3. 详细设计

### 3.1 模块作用域
*   **目标进程**：`system_server`（对应包名 `android`）。
*   **目标类**：`com.android.server.audio.AudioService`。

### 3.2 核心逻辑流程图
```mermaid
graph TD
    A[App请求音频焦点] --> B{Hook: requestAudioFocus}
    B --> C{判断请求类型}
    C -->|是通知类型| D[返回 AUDIOFOCUS_REQUEST_GRANTED]
    D --> E[阻断原方法执行]
    E --> F[系统不通知媒体App降低音量]
    C -->|非通知类型| G[执行原方法]
```

### 3.3 方法签名分析与适配

由于 Android 版本迭代，`AudioService` 的方法签名可能不同，需要做版本适配。以下是典型的目标方法：

*   **Android 8.0 - 11.0**:
    ```java
    // 方法名可能是 requestAudioFocus 或其重载
    public int requestAudioFocus(AudioAttributes aa, int durationHint, IBinder cb, IAudioFocusDispatcher fd, String clientId, String callingPackageName, int flags, IAudioPolicyCallback pcb)
    ```
*   **Android 12+**:
    参数可能封装为 `AudioFocusRequest` 对象，或增加了 `AudioPolicy` 参数。

**关键判断参数**：`AudioAttributes`。
我们需要通过反射调用 `AudioAttributes.getUsage()` 来判断声音类型。

### 3.4 需放行的声音类型（白名单）
为了不影响通话、闹钟等关键功能，**仅拦截**以下类型的焦点请求：
*   `AudioAttributes.USAGE_NOTIFICATION` (通知)
*   `AudioAttributes.USAGE_NOTIFICATION_RINGTONE` (通知铃声)
*   `AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT` (即时通讯通知)

**必须放行（不拦截）的类型**：
*   `USAGE_VOICE_COMMUNICATION` (通话)
*   `USAGE_MEDIA` (媒体播放 - 避免死锁)
*   `USAGE_ALARM` (闹钟)

---

## 4. 代码实现方案

### 4.1 Xposed 入口类
```java
public class MainHook implements IXposedHookLoadPackage {
    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // 仅 Hook system_server
        if (!"android".equals(lpparam.packageName)) return;

        // Hook AudioService
        hookAudioService(lpparam.classLoader);
    }
    
    private void hookAudioService(ClassLoader classLoader) {
        try {
            Class<?> audioServiceClass = XposedHelpers.findClass("com.android.server.audio.AudioService", classLoader);
            
            // Hook 所有 requestAudioFocus 的重载方法
            XposedBridge.hookAllMethods(audioServiceClass, "requestAudioFocus", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    // 1. 提取参数中的 AudioAttributes
                    AudioAttributes attributes = extractAudioAttributes(param.args);
                    
                    if (attributes == null) return; // 无法识别，不做处理

                    // 2. 判断是否为通知类型
                    int usage = attributes.getUsage();
                    if (isTargetNotificationUsage(usage)) {
                        XposedBridge.log("AudioForce: Blocked notification focus request -> " + usage);
                        
                        // 3. 返回成功状态码，并阻止原方法执行
                        // AudioManager.AUDIOFOCUS_REQUEST_GRANTED 常量值为 1
                        param.setResult(1); 
                    }
                }
            });
            
        } catch (Throwable t) {
            XposedBridge.log("AudioForce: Hook failed - " + t.getMessage());
        }
    }

    private AudioAttributes extractAudioAttributes(Object[] args) {
        // 这里需要根据实际反编译结果遍历参数
        // 通常 AudioAttributes 是第一个或第二个参数
        for (Object arg : args) {
            if (arg instanceof AudioAttributes) {
                return (AudioAttributes) arg;
            }
        }
        return null;
    }

    private boolean isTargetNotificationUsage(int usage) {
        return usage == AudioAttributes.USAGE_NOTIFICATION ||
               usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
               usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT;
    }
}
```

---

## 5. 风险控制与调试

### 5.1 风险点
1.  **系统无限重启**：Hook `system_server` 失败导致 `system_server` 崩溃，触发 Watchdog 重启系统。
2.  **通话无声**：如果误拦截了通话类型的焦点，将导致接电话听不到声音。
3.  **音频服务死锁**：如果拦截逻辑不当，可能导致所有 App 都无法申请到焦点。

### 5.2 安全编码规范
1.  **全局 Try-Catch**：所有 Hook 代码必须包裹在 `try-catch` 中，任何异常都不能抛出，只能记录日志。
2.  **类型安全检查**：在提取参数时，必须使用 `instanceof` 判断，防止参数位置变动导致的 ClassCastException。
3.  **默认放行原则**：如果逻辑判断遇到任何不确定情况（如参数为空、版本不匹配），**必须调用 `param.setResult(null)` 放弃拦截**，让原方法执行。

### 5.3 调试步骤
1.  **开启详细日志**：使用 `XposedBridge.log` 记录所有焦点请求的 `Usage` 和 `PackageName`。
2.  **测试用例**：
    *   播放音乐 -> 收到微信消息 -> 预期：音乐音量不变，微信提示音正常响。
    *   播放音乐 -> 来电 -> 预期：音乐暂停，铃声响起（验证未拦截通话）。
    *   播放音乐 -> 调节音量 -> 预期：系统音量调节正常。
3.  **异常恢复**：如果手机陷入无限重启，必须连接电脑进入 Fastboot/Recovery 模式，删除模块 APK 或通过 ADB 卸载模块。

---

## 6. 替代方案

如果在 `AudioService` 层拦截过于复杂或导致系统不稳定，可采用**备选方案**：

**Hook 媒体客户端的回调**：
*   **目标**：常用的音乐/视频 App（如网易云音乐、Spotify、酷狗）。
*   **原理**：这些 App 在收到 `onAudioFocusChange` 回调且类型为 `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` 时，会主动调低音量。
*   **实现**：Hook 这些 App 的 `AudioManager$OnAudioFocusChangeListener` 实现类，强制忽略 `AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK` 事件。
*   **优点**：不影响系统服务，稳定性高，不会导致系统重启。
*   **缺点**：需要针对每个 App 单独适配，无法覆盖系统全局（如游戏、网页视频）。

---

## 7. 总结

本方案通过 Hook `system_server` 进程中的 `AudioService`，精准识别通知类音频焦点请求并实施“欺骗式”放行，从系统底层解决了 ColorOS 通知声压低媒体音的问题。由于涉及系统核心进程，**开发时务必遵循“默认放行”原则，做好异常捕获和版本兼容**。