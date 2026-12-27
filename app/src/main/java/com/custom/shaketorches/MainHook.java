package com.custom.shaketorches;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.VibrationEffect;
import android.os.Vibrator;
import android.os.VibratorManager;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

public class MainHook implements IXposedHookLoadPackage {

    // 摇晃灵敏度阈值（数值越小越灵敏，默认 14.5f，适合单手甩动且不易日常走路误触）
    private static final float SHAKE_THRESHOLD = 14.5f;
    // 两次有效甩动的最大间隔（毫秒）
    private static final int SHAKE_WINDOW_MS = 600;
    // 触发后的冷却时间（防止连续开关闪烁）
    private static final int COOLDOWN_MS = 1200;

    private boolean isInitialized = false;
    private boolean isTorchOn = false;
    private boolean isNearPocket = false;
    private String torchCameraId = null;

    private int shakeCount = 0;
    private long lastShakeTime = 0;
    private long lastTriggerTime = 0;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        if (!"android".equals(lpparam.packageName)) return;

        try {
            Class<?> atClass = XposedHelpers.findClass("android.app.ActivityThread", lpparam.classLoader);
            XposedBridge.hookAllMethods(atClass, "systemMain", new XC_MethodHook() {
                @Override
                protected void afterHookedMethod(MethodHookParam param) {
                    new Handler(Looper.getMainLooper()).postDelayed(() -> initShakeService(lpparam.classLoader), 8000);
                }
            });
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch Hook Error: " + t.getMessage());
        }
    }

    private void initShakeService(ClassLoader classLoader) {
        if (isInitialized) return;
        try {
            Class<?> atClass = XposedHelpers.findClass("android.app.ActivityThread", classLoader);
            Object currentAt = XposedHelpers.callStaticMethod(atClass, "currentActivityThread");
            Context context = (Context) XposedHelpers.callMethod(currentAt, "getSystemContext");
            if (context == null) return;

            CameraManager cameraManager = (CameraManager) context.getSystemService(Context.CAMERA_SERVICE);
            SensorManager sensorManager = (SensorManager) context.getSystemService(Context.SENSOR_SERVICE);
            PowerManager powerManager = (PowerManager) context.getSystemService(Context.POWER_SERVICE);

            // 查找后置闪光灯 ID
            for (String id : cameraManager.getCameraIdList()) {
                CameraCharacteristics c = cameraManager.getCameraCharacteristics(id);
                Boolean flashAvailable = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                Integer lensFacing = c.get(CameraCharacteristics.LENS_FACING);
                if (Boolean.TRUE.equals(flashAvailable) && lensFacing != null && lensFacing == CameraCharacteristics.LENS_FACING_BACK) {
                    torchCameraId = id;
                    break;
                }
            }

            if (torchCameraId == null) return;

            // 同步系统手电筒开关状态（兼容控制中心手动开关）
            cameraManager.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override
                public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (cameraId.equals(torchCameraId)) {
                        isTorchOn = enabled;
                    }
                }
            }, new Handler(Looper.getMainLooper()));

            Sensor accelerometer = sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
            Sensor proximity = sensorManager.getDefaultSensor(Sensor.TYPE_PROXIMITY);

            SensorEventListener sensorListener = new SensorEventListener() {
                @Override
                public void onSensorChanged(SensorEvent event) {
                    if (event.sensor.getType() == Sensor.TYPE_PROXIMITY) {
                        isNearPocket = event.values[0] < proximity.getMaximumRange();
                        return;
                    }

                    if (event.sensor.getType() == Sensor.TYPE_ACCELEROMETER) {
                        // 口袋防误触检测
                        if (isNearPocket) return;

                        float x = event.values[0];
                        float y = event.values[1];
                        float z = event.values[2];

                        // 计算去除重力后的线性加速度模长
                        double acceleration = Math.sqrt(x * x + y * y + z * z) - SensorManager.GRAVITY_EARTH;

                        if (acceleration > SHAKE_THRESHOLD) {
                            long now = System.currentTimeMillis();
                            if (now - lastTriggerTime < COOLDOWN_MS) return;

                            if (now - lastShakeTime > SHAKE_WINDOW_MS) {
                                shakeCount = 1;
                            } else {
                                shakeCount++;
                            }
                            lastShakeTime = now;

                            // 连续甩动 2 次触发
                            if (shakeCount >= 2) {
                                shakeCount = 0;
                                lastTriggerTime = now;
                                toggleTorch(context, cameraManager, powerManager);
                            }
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(Sensor sensor, int accuracy) {}
            };

            // 注册传感器（SENSOR_DELAY_GAME 保证HyperOS 3.0下极低延迟响应）
            if (proximity != null) {
                sensorManager.registerListener(sensorListener, proximity, SensorManager.SENSOR_DELAY_NORMAL);
            }
            if (accelerometer != null) {
                sensorManager.registerListener(sensorListener, accelerometer, SensorManager.SENSOR_DELAY_GAME);
            }

            isInitialized = true;
            XposedBridge.log("ShakeTorch: HyperOS 3.0 服务初始化成功");
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch Init Error: " + t.getMessage());
        }
    }

    private void toggleTorch(Context context, CameraManager cameraManager, PowerManager powerManager) {
        try {
            // 息屏状态下短暂唤醒 CPU 确保指令下发到底层驱动
            PowerManager.WakeLock wl = powerManager.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "ShakeTorch:Toggle");
            wl.acquire(1000);

            boolean targetState = !isTorchOn;
            cameraManager.setTorchMode(torchCameraId, targetState);
            isTorchOn = targetState;

            // 短促震动反馈
            Vibrator vibrator;
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                VibratorManager vm = (VibratorManager) context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                vibrator = vm.getDefaultVibrator();
            } else {
                vibrator = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            }
            if (vibrator != null && vibrator.hasVibrator()) {
                vibrator.vibrate(VibrationEffect.createOneShot(45, VibrationEffect.DEFAULT_AMPLITUDE));
            }

            if (wl.isHeld()) wl.release();
        } catch (Throwable t) {
            XposedBridge.log("ShakeTorch Toggle Error: " + t.getMessage());
        }
    }
}
