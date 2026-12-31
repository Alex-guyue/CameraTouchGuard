package com.cameratouchguard.app.service;

import com.cameratouchguard.app.service.IShellTouchCallback;
import android.os.ParcelFileDescriptor;
import android.view.Surface;
import android.view.MotionEvent;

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

    // ===== 虚拟显示器（shell uid 建屏，画面流入应用进程提供的 Surface）=====
    // SurfaceControl.createDisplay(隐藏静态 API，scrcpy 同款)；返回 displayId（失败 -1）
    // 返回 "id:N"（displayId）或 "err:异常类:消息"（建屏失败原因）
    String createVirtualDisplay(String name, int w, int h, int dpi, in Surface surface);
    boolean releaseVirtualDisplay();
    // 触摸注入：把物理屏事件转发到虚拟屏（shell 持 INJECT_EVENTS）
    boolean injectMotion(in MotionEvent ev, int displayId);

    // ===== v0.2.8o shell 实时录屏（无需用户态 MediaProjection 授权）=====
    // screenrecord --output-format=h264 经管道输出 H.264 裸流；返回读端 FD（失败 null）。
    // shell uid 持 READ_FRAME_BUFFER，无授权弹窗、无跳转；180s 上限由应用侧自动重启续流。
    // v0.2.8o 废弃：ART 上 Process 管道流不能 cast FileOutputStream 且 outputStream 是
    // 写向子进程 stdin 的写端（方向错误）；FD 跨进程方案整体不可行，改用 binder 流回调。
    ParcelFileDescriptor openScreenStream(int sizeW, int sizeH, int bitRateKbps);
    // v0.2.8o binder 流回调版：stdout→ShellService 读线程→onData 分块回传（无文件中转）
    // 返回 true=已启动（1.2s 内确认编码输出）；应用侧长按同一 stopScreenStream() 停止。
    boolean openScreenStreamV2(int sizeW, int sizeH, int bitRateKbps, com.cameratouchguard.app.service.IShellStreamCallback cb);
    void stopScreenStream();
}
