package com.cameratouchguard.app.service

import android.os.Parcel
import android.os.Parcelable

/**
 * 触摸驱动原始触点（getevent 协议 B 解析结果）。
 * 坐标为屏幕绝对像素；pressure/major 为驱动原始值（不同设备量纲不同）。
 */
class TouchContact() : Parcelable {

    var id: Int = -1        // ABS_MT_TRACKING_ID（<0 表示已抬起）
    var x: Int = 0          // ABS_MT_POSITION_X
    var y: Int = 0          // ABS_MT_POSITION_Y
    var pressure: Int = 0   // ABS_MT_PRESSURE
    var major: Int = 0      // ABS_MT_TOUCH_MAJOR

    constructor(p: Parcel) : this() {
        id = p.readInt()
        x = p.readInt()
        y = p.readInt()
        pressure = p.readInt()
        major = p.readInt()
    }

    override fun writeToParcel(p: Parcel, flags: Int) {
        p.writeInt(id)
        p.writeInt(x)
        p.writeInt(y)
        p.writeInt(pressure)
        p.writeInt(major)
    }

    override fun describeContents(): Int = 0

    companion object CREATOR : Parcelable.Creator<TouchContact> {
        override fun createFromParcel(p: Parcel): TouchContact = TouchContact(p)
        override fun newArray(size: Int): Array<TouchContact?> = arrayOfNulls(size)
    }
}
