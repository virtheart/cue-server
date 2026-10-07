package com.virtheart.palink.core.web;

/**
 * 统一响应体：成功与失败都是这一个形状，客户端只需要一条解析路径。
 *
 * @param code 与 HTTP 状态码同值（200 成功；400 参数/业务不合法；401 未登录；403 无权限；
 *             404 不存在；409 冲突；500 服务端异常）。不另立业务码字典——HTTP 已经表达了结果类别，
 *             再加一套编号只会变成需要同步的第二份事实。
 * @param msg  给使用者看的一句话，成功固定是 {@code ok}，失败是可直接展示的原因
 * @param data 业务数据；无返回值的接口为 null
 */
public record Result<T>(int code, String msg, T data) {

    public static <T> Result<T> ok(T data) {
        return new Result<>(200, "ok", data);
    }

    public static Result<Void> ok() {
        return new Result<>(200, "ok", null);
    }

    public static <T> Result<T> fail(int code, String msg) {
        return new Result<>(code, msg, null);
    }
}
