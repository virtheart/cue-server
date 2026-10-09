package com.virtheart.palink.entity.vo;

import com.virtheart.palink.core.file.AvatarView;
import com.virtheart.palink.entity.Agent;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 对外的智能体形状。
 *
 * <p>理由与 {@link UserVO} 一样：头像库里存 key、展示要 URL，这件事只在 {@link #of} 里做一次。
 *
 * <p>刻意不含 {@code userId}：归属是服务层做隔离用的内部条件，回给客户端只是多递一个能被拿去填别的请求的参数
 * （端上 {@code cue/lib/models/agent.dart} 也没读它）。
 */
@Data
public class AgentVO {

    private Long id;
    private String name;

    /** 可直接显示的头像地址，由 {@link AvatarView} 从对象 key 现签，会过期，别存。 */
    private String avatar;

    /** 头像的对象 key；端上拿它当图片缓存键。 */
    private String avatarKey;

    private String systemPrompt;

    /** 性别：MALE / FEMALE / UNKNOWN。 */
    private String gender;

    /** 年纪（岁），null=未设定。 */
    private Integer age;

    /** 人格描述。 */
    private String persona;

    /** 喜好，逗号分隔原样给（端上按逗号切成行展示）。 */
    private String likes;

    private String toolsAllow;
    private String toolsDeny;
    private String status;
    private LocalDateTime createTime;
    private LocalDateTime updateTime;

    /**
     * @param agent 实体，不可为 null
     * @param view  头像展开器
     * @return 对外形状
     */
    public static AgentVO of(Agent agent, AvatarView view) {
        AgentVO vo = new AgentVO();
        vo.setId(agent.getId());
        vo.setName(agent.getName());
        vo.setAvatar(view.url(agent.getAvatar()));
        vo.setAvatarKey(view.key(agent.getAvatar()));
        vo.setSystemPrompt(agent.getSystemPrompt());
        vo.setGender(agent.getGender());
        vo.setAge(agent.getAge());
        vo.setPersona(agent.getPersona());
        vo.setLikes(agent.getLikes());
        vo.setToolsAllow(agent.getToolsAllow());
        vo.setToolsDeny(agent.getToolsDeny());
        vo.setStatus(agent.getStatus());
        vo.setCreateTime(agent.getCreateTime());
        vo.setUpdateTime(agent.getUpdateTime());
        return vo;
    }
}
