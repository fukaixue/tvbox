package com.github.tvbox.osc.server;

/**
 * 最小桩：catvod 引擎仅用 getAddress(local) 解析 clan:// 地址。
 * 本地文件服务未实现，clan://localhost/ 映射到外部存储根。
 */
public class ControlManager {
    private static ControlManager manager;

    public static ControlManager get() {
        if (manager == null) manager = new ControlManager();
        return manager;
    }

    public String getAddress(boolean local) {
        return "http://127.0.0.1:9978";
    }
}
