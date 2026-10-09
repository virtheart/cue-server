package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 系统内置的 Agent 默认头像，对应表 cue_default_avatar。
 *
 * <p>它是平台资源，不属于任何用户，所以没有 {@code userId}，命名空间也在 {@code system/avatars/} 下
 * （与用户自传的 {@code users/{userId}/} 分开，见 {@code ObjectKeys}）。
 *
 * <p>{@link #avatarKey} 存对象 key 不存地址——桶私有，链接会过期，存下来就是定时失效的数据。
 */
@Data
@TableName("cue_default_avatar")
public class BuiltinAvatar {

    /** 内置头像 ID，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 标识，来自内置文件名，如 coder、planner。 */
    private String name;

    /** 本桶对象 key，形如 {@code system/avatars/coder.png}；唯一键，/init 靠它做幂等。 */
    private String avatarKey;

    /** 展示顺序，小的在前。 */
    private Integer sort;

    /** 是否可选：0 停用（已引用它的 Agent 照常显示，新的选择里不再出现），1 启用。 */
    private Integer enabled;

    /** 创建时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，由 MySQL 的 ON UPDATE 自动维护。 */
    private LocalDateTime updateTime;
}
