package com.virtheart.palink.core.web;

import com.virtheart.palink.core.exception.BizException;
import org.springframework.http.HttpStatus;

/**
 * 分页入参的统一上限。
 *
 * <p>放在这里而不是各控制器各写一个常量：所有翻页入口必须给同一条限制，
 * 否则前端换一个接口就能绕过。
 */
public final class PageLimit {

    /** 单页最多 100 条，避免客户端传一个巨大的 size 把整张表拉走 */
    public static final long MAX_SIZE = 100;

    private PageLimit() {
    }

    /**
     * @param size 客户端请求的每页条数
     * @throws BizException 超过 {@link #MAX_SIZE} 时 400
     */
    public static void check(long size) {
        if (size > MAX_SIZE) {
            throw new BizException(HttpStatus.BAD_REQUEST.value(), "单页最多 " + MAX_SIZE + " 条");
        }
    }
}
