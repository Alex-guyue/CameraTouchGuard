package com.cameratouchguard.app.service;

import com.cameratouchguard.app.service.TouchContact;

// 应用侧回调：每帧当前所有活动触点（id>=0），无触摸时为空数组
interface IShellTouchCallback {
    void onFrame(in TouchContact[] contacts);
}
