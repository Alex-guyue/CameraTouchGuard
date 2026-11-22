package com.cameratouchguard.app.service;

// 运行在 Shizuku 服务进程内（adb shell / root 身份）的命令执行接口
interface IShellService {
    String exec(String cmd);
    void exit();
}
