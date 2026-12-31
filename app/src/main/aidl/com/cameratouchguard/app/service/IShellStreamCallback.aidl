package com.cameratouchguard.app.service;

// v0.2.8o 实时录屏流回调（binder 流）：ShellService 读线程把 screenrecord stdout
// 分块经 binder 回传给应用进程——绕开 ART 的 Process 管道流不可 cast FileOutputStream、
// p.outputStream 方向错误、文件中转存储增长三重问题；onData 传空数组即流结束。
interface IShellStreamCallback {
    // chunk=H.264 裸流字节（64KB 块）；onData 收到长度 0 的数组表示流已正常结束
    void onData(in byte[] chunk);
}
