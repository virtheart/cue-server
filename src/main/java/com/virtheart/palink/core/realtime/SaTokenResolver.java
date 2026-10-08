package com.virtheart.palink.core.realtime;

import cn.dev33.satoken.stp.StpUtil;
import org.springframework.stereotype.Component;

/**
 * Sa-Token 实现：不自己解析 token 形状，注销/冻结都由 Sa-Token 的状态机一并裁决。
 */
@Component
public class SaTokenResolver implements TokenResolver {

    @Override
    public Long userIdOf(String token) {
        if (token == null || token.isBlank()) {
            return null;
        }
        Object loginId = StpUtil.getLoginIdByToken(token);
        return loginId == null ? null : Long.valueOf(loginId.toString());
    }
}
