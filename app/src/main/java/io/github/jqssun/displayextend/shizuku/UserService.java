package io.github.jqssun.displayextend.shizuku;

import android.content.Context;
import android.content.Intent;
import android.hardware.display.IDisplayManager;
import android.os.Build;
import android.os.IBinder;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.util.Log;
import android.view.Display;
import androidx.annotation.Keep;
import rikka.shizuku.SystemServiceHelper;

public class UserService extends IUserService.Stub {
  private Context context;
  private boolean listenVolumeKey = false;
  private Process listenVolumeKeyProcess;
  private Thread volumeKeyThread;

  public UserService() {
    Log.i("UserService", "constructor");
  }

  @Keep
  public UserService(Context context) {
    this.context = context;
    Log.i("UserService", "constructor with Context: context=" + context.toString());
  }

  /** reserved destroy method */
  @Override
  public void destroy() {
    Log.i("UserService", "destroy");
    stopListenVolumeKey();
    System.exit(0);
  }

  @Override
  public void exit() {
    destroy();
  }

  @Override
  public void fetchLogs(ParcelFileDescriptor sink) throws RemoteException {
    try (java.io.OutputStream out = new ParcelFileDescriptor.AutoCloseOutputStream(sink)) {
      Process process = Runtime.getRuntime().exec(new String[] {"logcat", "-d"});
      try (java.io.InputStream in = process.getInputStream()) {
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
          out.write(buf, 0, n);
        }
      }
      out.flush();
      process.waitFor();
    } catch (Exception e) {
      Log.e("UserService", "logcat -d failed", e);
      throw new RemoteException("Failed to execute logcat -d: " + e.getMessage());
    }
  }

  @Override
  public String dumpInput() throws RemoteException {
    return _exec("dumpsys", "input");
  }

  /**
   * 以 shell 身份执行一条完整命令,返回 {@code "<exitCode>\n<stdout+stderr>"}。
   *
   * <p>本进程本身就是由 Shizuku 以 shell(uid 2000)身份拉起的,所以这里直接 {@code Runtime.exec}
   * 就等于在 adb shell 里执行,不需要再用 su。stderr 用独立线程读取,避免命令输出把管道写满后死锁。
   */
  @Override
  public String execCommand(String command) throws RemoteException {
    try {
      Process process = Runtime.getRuntime().exec(new String[] {"sh", "-c", command});
      final StringBuilder errorBuffer = new StringBuilder();
      Thread errorReader =
          new Thread(
              () -> {
                try (java.io.BufferedReader reader =
                    new java.io.BufferedReader(
                        new java.io.InputStreamReader(
                            process.getErrorStream(), java.nio.charset.StandardCharsets.UTF_8))) {
                  String line;
                  while ((line = reader.readLine()) != null) {
                    errorBuffer.append(line).append('\n');
                  }
                } catch (Exception ignored) {
                  // stderr 读不到不影响主流程
                }
              });
      errorReader.start();
      String stdout = _readStream(process.getInputStream());
      errorReader.join();
      int exitCode = process.waitFor();
      return exitCode + "\n" + stdout + errorBuffer;
    } catch (Exception e) {
      Log.e("UserService", "execute command failed: " + command, e);
      throw new RemoteException("Failed to execute command: " + e.getMessage());
    }
  }

  private String _readStream(java.io.InputStream in) throws Exception {
    StringBuilder sb = new StringBuilder();
    try (java.io.BufferedReader reader =
        new java.io.BufferedReader(
            new java.io.InputStreamReader(in, java.nio.charset.StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        sb.append(line).append('\n');
      }
    }
    return sb.toString();
  }

  // ------------------------------------------------------------------
  // 外接显示器音频控制
  // ------------------------------------------------------------------

  /** AudioDeviceAttributes.ROLE_OUTPUT */
  private static final int ROLE_OUTPUT = 2;
  /** AudioManager.DEVICE_STATE_UNAVAILABLE / AVAILABLE */
  private static final int STATE_UNAVAILABLE = 0;
  private static final int STATE_AVAILABLE = 1;
  /** 需要通过音频策略"摘掉"的设备类型:HDMI、HDMI_ARC、HDMI_EARC。 */
  private static final int[] EXTERNAL_AUDIO_TYPES = {9, 10, 29};

  /** 非 SDK 接口豁免只需要申请一次。 */
  private static boolean hiddenApiExempted = false;

  /** 接口彻底用不了的标记,客户端据此判定失败。 */
  public static final int RESULT_UNAVAILABLE = -1000;

  /**
   * 停用 / 恢复外接显示器的音频输出。
   *
   * <p>做法是把 HDMI 类的音频设备在 AudioPolicyService 里标记成 <em>不可用</em>,系统随即把音频重新路由回
   * 手机扬声器。走的是 {@code AudioSystem.setDeviceConnectionState},该接口需要 MODIFY_AUDIO_ROUTING,
   * 而 shell(uid 2000) 身份本身就带有这个权限 —— 本进程正是 Shizuku 用 shell 身份拉起的,所以不需要
   * root。
   *
   * <p>之所以用反射而不是直接引用:该方法在 Android 13 之后参数从「设备掩码」改成了
   * {@code AudioDeviceAttributes},{@code AudioFormatDescription} 参数还在 3 参 / 4 参之间反复变动,
   * 编译期写死任何一个签名都会在别的版本上直接崩。这里遍历所有同名重载逐个试,谁能调通就用谁。
   */
  @Override
  public int setExternalAudioBlocked(boolean blocked) throws RemoteException {
    _exemptHiddenApi();
    int state = blocked ? STATE_UNAVAILABLE : STATE_AVAILABLE;
    int lastStatus = RESULT_UNAVAILABLE;
    boolean anyCallWorked = false;
    for (int type : EXTERNAL_AUDIO_TYPES) {
      try {
        int status = _applyDeviceState(type, state);
        Log.i(
            "UserService",
            "setDeviceConnectionState type=" + type + " state=" + state + " -> " + status);
        lastStatus = status;
        anyCallWorked = true;
      } catch (Throwable e) {
        // 该类型在这台设备上可能根本不存在,或者反射签名对不上,继续试下一个
        Log.w("UserService", "setDeviceConnectionState type=" + type + " failed", e);
      }
    }
    return anyCallWorked ? lastStatus : RESULT_UNAVAILABLE;
  }

  /** 对单个设备类型设置连接状态,返回 AudioPolicyService 的状态码。 */
  private static int _applyDeviceState(int type, int state) throws Exception {
    Object attributes = _newAudioDeviceAttributes(type);
    if (attributes == null) {
      throw new IllegalStateException("android.media.AudioDeviceAttributes 不可用");
    }
    Class<?> audioSystem = Class.forName("android.media.AudioSystem");
    Exception lastError = null;
    for (java.lang.reflect.Method method : audioSystem.getDeclaredMethods()) {
      if (!"setDeviceConnectionState".equals(method.getName())) {
        continue;
      }
      Class<?>[] parameterTypes = method.getParameterTypes();
      // 新版签名首参是 AudioDeviceAttributes,旧版是 int 掩码,这里只认新版
      if (parameterTypes.length < 2
          || !parameterTypes[0].isInstance(attributes)
          || parameterTypes[1] != int.class) {
        continue;
      }
      try {
        method.setAccessible(true);
        Object[] args = new Object[parameterTypes.length];
        args[0] = attributes;
        args[1] = state;
        // 其余参数:引用类型传 null,基本类型必须给零值。
        // Android 17 上第 3 个参数是 int,传 null 会抛
        // "argument 3 has type int, got null",导致所有签名都调不通。
        for (int i = 2; i < parameterTypes.length; i++) {
          args[i] = _defaultValue(parameterTypes[i]);
        }
        Object result = method.invoke(null, args);
        return result instanceof Integer ? (Integer) result : 0;
      } catch (Exception e) {
        lastError = e;
      }
    }
    if (lastError != null) {
      throw lastError;
    }
    throw new NoSuchMethodException("AudioSystem.setDeviceConnectionState 没有可用签名");
  }

  /** 反射调用时基本类型参数不能传 null,按类型给零值。 */
  private static Object _defaultValue(Class<?> type) {
    if (!type.isPrimitive()) return null;
    if (type == boolean.class) return false;
    if (type == byte.class) return (byte) 0;
    if (type == short.class) return (short) 0;
    if (type == int.class) return 0;
    if (type == long.class) return 0L;
    if (type == float.class) return 0f;
    if (type == double.class) return 0d;
    if (type == char.class) return (char) 0;
    return null;
  }

  /**
   * 让本进程豁免 Android P 起的非 SDK 接口限制。
   *
   * <p>这里要反射 {@code android.media.AudioSystem} 这种 hidden API。本进程是 Shizuku 用
   * app_process 起的 shell(uid 2000) 进程,通常已经在豁免名单里,但先把话说清楚更保险 ——
   * 万一哪天厂商收紧策略,这段能兜住。失败就算了,不影响后面的调用。
   */
  private static void _exemptHiddenApi() {
    if (hiddenApiExempted) {
      return;
    }
    hiddenApiExempted = true;
    try {
      Class<?> vmRuntime = Class.forName("dalvik.system.VMRuntime");
      java.lang.reflect.Method getRuntime = vmRuntime.getDeclaredMethod("getRuntime");
      getRuntime.setAccessible(true);
      Object runtime = getRuntime.invoke(null);
      java.lang.reflect.Method setExemptions =
          vmRuntime.getDeclaredMethod("setHiddenApiExemptions", String[].class);
      setExemptions.setAccessible(true);
      setExemptions.invoke(runtime, (Object) new String[] {"Landroid/media/"});
      Log.i("UserService", "hidden api exemptions applied");
    } catch (Throwable e) {
      Log.w("UserService", "hidden api exemption unavailable (通常无妨): " + e);
    }
  }

  /** 构造 {@code AudioDeviceAttributes},兼容 3 参与 4 参两种构造。 */
  private static Object _newAudioDeviceAttributes(int type) {
    try {
      Class<?> clazz = Class.forName("android.media.AudioDeviceAttributes");
      for (int wanted : new int[] {3, 4}) {
        for (java.lang.reflect.Constructor<?> constructor : clazz.getDeclaredConstructors()) {
          Class<?>[] parameterTypes = constructor.getParameterTypes();
          if (parameterTypes.length != wanted
              || parameterTypes[0] != int.class
              || parameterTypes[1] != int.class
              || parameterTypes[2] != String.class) {
            continue;
          }
          Object[] args = new Object[wanted];
          args[0] = ROLE_OUTPUT;
          args[1] = type;
          args[2] = "";
          if (wanted == 4) {
            args[3] = "";
          }
          constructor.setAccessible(true);
          return constructor.newInstance(args);
        }
      }
    } catch (Throwable e) {
      Log.w("UserService", "构造 AudioDeviceAttributes 失败", e);
    }
    return null;
  }

  private String _exec(String... command) throws RemoteException {
    try {
      Process process = Runtime.getRuntime().exec(command);
      java.io.BufferedReader reader =
          new java.io.BufferedReader(new java.io.InputStreamReader(process.getInputStream()));

      StringBuilder output = new StringBuilder();
      String line;
      while ((line = reader.readLine()) != null) {
        output.append(line).append("\n");
      }

      reader.close();
      process.waitFor();

      return output.toString();
    } catch (Exception e) {
      Log.e("UserService", "execute command failed: " + command, e);
      throw new RemoteException("Failed to execute command: " + command + " " + e.getMessage());
    }
  }

  public void setScreenPower(int powerMode) {
    Log.i("UserService", "try to setScreenPower: " + powerMode);
    IDisplayManager displayManager =
        IDisplayManager.Stub.asInterface(
            SystemServiceHelper.getSystemService(Context.DISPLAY_SERVICE));
    if (Build.VERSION.SDK_INT >= 35) {
      if (powerMode == SurfaceControl.POWER_MODE_OFF) {
        try {
          displayManager.requestDisplayPower(Display.DEFAULT_DISPLAY, false);
          Log.i("UserService", "requestDisplayPower by bool");
        } catch (Throwable e) {
          Log.e("UserService", "failed to power off screen", e);
          try {
            displayManager.requestDisplayPower(
                Display.DEFAULT_DISPLAY, SurfaceControl.POWER_MODE_OFF);
            Log.i("UserService", "requestDisplayPower by int");
          } catch (Throwable e2) {
            Log.e("UserService", "failed to power off screen", e2);
          }
        }
      } else {
        try {
          displayManager.requestDisplayPower(Display.DEFAULT_DISPLAY, true);
          Log.i("UserService", "requestDisplayPower by bool");
        } catch (Throwable e) {
          Log.e("UserService", "failed to power up screen", e);
          try {
            displayManager.requestDisplayPower(
                Display.DEFAULT_DISPLAY, SurfaceControl.POWER_MODE_NORMAL);
            Log.i("UserService", "requestDisplayPower by int");
          } catch (Throwable e2) {
            Log.e("UserService", "failed to power up screen", e2);
          }
        }
      }
    } else {
      IBinder d = SurfaceControl.getBuiltInDisplay();
      if (d == null) {
        Log.i("UserService", "Could not get built-in display");
      } else {
        SurfaceControl.setDisplayPowerMode(d, powerMode);
        Log.i("UserService", "setDisplayPowerMode success");
      }
    }
  }

  public void startListenVolumeKey() throws RemoteException {
    if (listenVolumeKey) {
      return;
    }
    listenVolumeKey = true;
    Thread thread =
        new Thread(
            () -> {
              try {
                listenVolumeKeyProcess = Runtime.getRuntime().exec(new String[] {"getevent"});
                java.io.BufferedReader reader =
                    new java.io.BufferedReader(
                        new java.io.InputStreamReader(listenVolumeKeyProcess.getInputStream()));
                while (true) {
                  String line = reader.readLine();
                  if (line == null || !listenVolumeKey) {
                    break;
                  }
                  if (!line.endsWith("0000 0000 00000000")
                      && (line.endsWith("0001 0072 00000001")
                          || line.endsWith("0001 0073 00000001"))) {
                    Log.i("UserService", "try to exit pure black activity");
                    setScreenPower(SurfaceControl.POWER_MODE_NORMAL);
                    if (context != null) {
                      Intent intent = new Intent("io.github.jqssun.displayextend.EXIT_PURE_BLACK");
                      intent.setPackage("io.github.jqssun.displayextend");
                      context.sendBroadcast(intent);
                    } else {
                      Log.i("UserService", "context is null, can not send EXIT_PURE_BLACK");
                    }
                  }
                }
                reader.close();
                listenVolumeKeyProcess.waitFor();
                listenVolumeKeyProcess.destroyForcibly();
              } catch (Exception e) {
                Log.e("UserService", "Listen volume key failed", e);
              }
            });
    volumeKeyThread = thread;
    thread.start();
  }

  public void stopListenVolumeKey() {
    listenVolumeKey = false;
    if (listenVolumeKeyProcess != null) {
      listenVolumeKeyProcess.destroyForcibly();
      listenVolumeKeyProcess = null;
    }
    if (volumeKeyThread != null) {
      volumeKeyThread.interrupt();
      volumeKeyThread = null;
    }
  }
}
