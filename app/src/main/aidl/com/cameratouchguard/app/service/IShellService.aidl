package com.cameratouchguard.app.service;

import com.cameratouchguard.app.service.IShellTouchCallback;

// 运行在 Shizuku 服务进程内（adb shell / root 身份）的命令执行接口
interface IShellService {
    String exec(String cmd);
    void exit();

    // 触摸驱动原始数据流（getevent）：按 SYN_REPORT 帧回调多指触点
    // screenW=屏幕宽(px) halfH=防护半屏高(px) inverted=是否上下反转
    void startTouchStream(IShellTouchCallback cb, int screenW, int halfH, boolean inverted);
    void stopTouchStream();

    // 流诊断统计（应用侧心跳轮询，用于区分 getevent 无输出/解析失败/回调断链）
    String streamStats();
}
