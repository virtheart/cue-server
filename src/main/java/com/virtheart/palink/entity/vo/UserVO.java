package com.virtheart.palink.entity.vo;

import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.entity.User;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 对外的用户资料。
 *
 * <p>存在的理由有两个：把 {@code password} 挡在响应外面，以及把"头像存 key、展示要 URL"
 * 这件事收在一个地方做完。
 *
 * <p>字段名与 {@link User} 实体逐一对应（端上 {@code cue/lib/models/user.dart} 就是按这些键取值的），
 * 差别只有两处：没有 {@code password}，以及 {@code avatar} 给的是展开后的完整地址。
 */
@Data
public class UserVO {

    private Long id;
    private String username;
    private String nickname;

    /** 可直接显示的头像地址，由 {@link AvatarView} 从对象 key 现签，会过期，别存。 */
    private String avatar;

    /** 头像的对象 key；端上拿它当图片缓存键（地址每次响应都不同，用地址当键就命不中盘缓存）。 */
    private String avatarKey;

    private String email;
    private String phone;
    private Integer status;
    private LocalDateTime lastLoginTime;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /**
     * @param user 实体，不可为 null
     * @param view 头像展开器
     * @return 对外形状
     */
    public static UserVO of(User user, AvatarView view) {
        UserVO vo = new UserVO();
        vo.setId(user.getId());
        vo.setUsername(user.getUsername());
        vo.setNickname(user.getNickname());
        vo.setAvatar(view.url(user.getAvatar()));
        vo.setAvatarKey(view.key(user.getAvatar()));
        vo.setEmail(user.getEmail());
        vo.setPhone(user.getPhone());
        vo.setStatus(user.getStatus());
        vo.setLastLoginTime(user.getLastLoginTime());
        vo.setCreateTime(user.getCreateTime());
        vo.setUpdateTime(user.getUpdateTime());
        return vo;
    }
}
