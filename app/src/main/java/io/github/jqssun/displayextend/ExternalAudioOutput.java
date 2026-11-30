package io.github.jqssun.displayextend;

import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import io.github.jqssun.displayextend.shizuku.IUserService;
import io.github.jqssun.displayextend.shizuku.ShellExecutor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 停用 / 恢复外接显示器(HDMI、USB-C DP alt-mode)的音频输出,让声音始终从手机扬声器出来。
 *
 * <p>真正的动作在 {@link IUserService#setExternalAudioBlocked} 里完成 —— 那个进程由 Shizuku 以
 * shell(uid 2000)身份拉起,shell 自带 MODIFY_AUDIO_ROUTING 权限,足以改写音频策略,不需要 root。
 */
public class ExternalAudioOutput {

  private static final String TAG = "ExternalAudioOutput";

  /** UserService 里约定的「接口不可用」返回码。 */
  private static final int RESULT_UNAVAILABLE = -1000;
  /** AUDIO_STATUS_INVALID_OPERATION:接口调通了,但该设备当前没连接,操作无实际效果。 */
  private static final int STATUS_INVALID_OPERATION = -4;

  private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor();
  private static final Handler MAIN_HANDLER = new Handler(Looper.getMainLooper());

  public interface Callback {
    /**
     * @param success 接口是否被成功调用(不代表设备一定存在)
     * @param status  AudioPolicyService 返回的原始状态码
     * @param deviceAbsent 设备当前没连接,这次操作对已插的屏不起作用
     */
    void onResult(boolean success, int status, boolean deviceAbsent);
  }

  public static void setBlocked(boolean blocked, Callback callback) {
    EXECUTOR.execute(
        () -> {
          boolean success = false;
          int status = RESULT_UNAVAILABLE;
          IUserService service = ShellExecutor.ensureUserService();
          if (service != null) {
            try {
              status = service.setExternalAudioBlocked(blocked);
              success = status != RESULT_UNAVAILABLE;
            } catch (Throwable e) {
              Log.w(TAG, "调用 setExternalAudioBlocked 失败", e);
            }
          } else {
            Log.w(TAG, "UserService 不可用,无法调整外接音频");
          }
          final boolean finalSuccess = success;
          final int finalStatus = status;
          final boolean deviceAbsent = success && status == STATUS_INVALID_OPERATION;
          MAIN_HANDLER.post(
              () -> {
                if (callback != null) {
                  callback.onResult(finalSuccess, finalStatus, deviceAbsent);
                }
              });
        });
  }
}
