package com.lzb.audiohook;

import android.media.AudioAttributes;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * Xposed 模块入口类
 * 用于 Hook system_server 中的 AudioService，拦截通知类音频焦点请求
 * 实现通知声音与媒体声音并发播放且互不干扰
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TARGET_PACKAGE = "android";
    private static final String AUDIO_SERVICE_CLASS = "com.android.server.audio.AudioService";

    // 日志标签
    private static final String TAG = "AudioHook";

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) throws Throwable {
        // 仅 Hook system_server 进程
        if (!TARGET_PACKAGE.equals(lpparam.packageName)) {
            return;
        }

        XposedBridge.log(TAG + ": Hooking system_server process...");

        // Hook AudioService
        hookAudioService(lpparam.classLoader);
    }

    /**
     * Hook AudioService 中的 requestAudioFocus 方法
     */
    private void hookAudioService(ClassLoader classLoader) {
        try {
            Class<?> audioServiceClass = XposedHelpers.findClass(AUDIO_SERVICE_CLASS, classLoader);

            XposedBridge.log(TAG + ": Found AudioService class, hooking methods...");

            // Hook 所有 requestAudioFocus 重载方法
            XposedBridge.hookAllMethods(audioServiceClass, "requestAudioFocus", new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) throws Throwable {
                    try {
                        // 1. 提取参数中的 AudioAttributes
                        AudioAttributes attributes = extractAudioAttributes(param.args);

                        if (attributes == null) {
                            // 无法识别，不做处理
                            return;
                        }

                        // 2. 判断是否为通知类型
                        int usage = attributes.getUsage();

                        if (isTargetNotificationUsage(usage)) {
                            // 记录日志
                            String clientId = extractClientId(param.args);
                            XposedBridge.log(TAG + ": Blocked notification focus request -> usage=" + usage + ", client=" + clientId);

                            // 3. 返回成功状态码，并阻止原方法执行
                            // AudioManager.AUDIOFOCUS_REQUEST_GRANTED = 1
                            param.setResult(1);
                        }
                    } catch (Throwable t) {
                        // 全局 Try-Catch，确保任何异常都不会抛出
                        XposedBridge.log(TAG + ": Error in hook - " + t.getMessage());
                        // 发生异常时不拦截，让原方法执行
                    }
                }
            });

            XposedBridge.log(TAG + ": Hook installed successfully");

        } catch (Throwable t) {
            XposedBridge.log(TAG + ": Failed to hook AudioService - " + t.getMessage());
        }
    }

    /**
     * 从参数中提取 AudioAttributes
     * Android 8.0-11.0 和 12+ 的参数顺序可能不同，需要遍历查找
     */
    private AudioAttributes extractAudioAttributes(Object[] args) {
        if (args == null || args.length == 0) {
            return null;
        }

        for (Object arg : args) {
            if (arg instanceof AudioAttributes) {
                return (AudioAttributes) arg;
            }
        }
        return null;
    }

    /**
     * 提取客户端 ID 用于日志
     */
    private String extractClientId(Object[] args) {
        if (args == null || args.length == 0) {
            return "unknown";
        }

        // 通常 clientId 是 String 类型参数，位置因版本而异
        for (Object arg : args) {
            if (arg instanceof String) {
                String str = (String) arg;
                if (!str.isEmpty() && str.length() < 100) {
                    return str;
                }
            }
        }
        return "unknown";
    }

    /**
     * 判断是否为需要拦截的通知类型
     * 仅拦截以下类型：
     * - USAGE_NOTIFICATION (通知)
     * - USAGE_NOTIFICATION_RINGTONE (通知铃声)
     * - USAGE_NOTIFICATION_COMMUNICATION_INSTANT (即时通讯通知)
     */
    private boolean isTargetNotificationUsage(int usage) {
        return usage == AudioAttributes.USAGE_NOTIFICATION ||
               usage == AudioAttributes.USAGE_NOTIFICATION_RINGTONE ||
               usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT ||
               usage == AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_REQUEST;
    }
}