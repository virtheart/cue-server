package com.virtheart.palink.entity.vo;

import com.virtheart.palink.entity.User;

/**
 * 建号类接口的返回：够前端立刻显示和后续调用，不用拿着 id 再查一次详情。
 *
 * @param id       新用户 id
 * @param username 登录名
 * @param nickname 昵称，可为空
 */
public record UserBriefVO(Long id, String username, String nickname) {

    public static UserBriefVO of(User user) {
        return new UserBriefVO(user.getId(), user.getUsername(), user.getNickname());
    }
}
