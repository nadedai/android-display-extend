package io.github.jqssun.displayextend.shizuku;

import android.os.ParcelFileDescriptor;

interface IUserService {

    void destroy() = 16777114; // destroy method defined by Shizuku server

    void exit() = 1; // exit method defined by user

    void fetchLogs(in ParcelFileDescriptor sink) = 2;

    String dumpInput() = 3;

    void setScreenPower(int powerMode) = 4;

    void startListenVolumeKey() = 5;

    void stopListenVolumeKey() = 6;

    // 以 shell 身份执行一条 shell 命令,返回 "<exitCode>\n<stdout+stderr>"
    String execCommand(String command) = 7;

    // 停用/恢复外接显示器(HDMI/DP)的音频输出。
    // 返回 AudioPolicyService 的状态码;-1000 表示接口完全不可用(反射全部失败)
    int setExternalAudioBlocked(boolean blocked) = 8;
}
