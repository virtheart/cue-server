package com.virtheart.palink.core.exception;

import lombok.Getter;

/**
 * 业务异常：由服务层主动抛出，交给 {@link GlobalExceptionHandler} 转成 HTTP 响应。
 *
 * <p>只携带 HTTP 状态码和一句给用户的话，不承担错误码字典——MVP 阶段前端按状态码分支即可。
 */
@Getter
public class BizException extends RuntimeException {

    private final int status;

    public BizException(String message) {
        this(400, message);
    }

    public BizException(int status, String message) {
        super(message);
        this.status = status;
    }

    /**
     * 资源不存在（404），与参数不合法（400）区分开，便于前端判断是重试还是改输入。
     */
    public static BizException notFound(String message) {
        return new BizException(404, message);
    }

}
