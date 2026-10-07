package com.virtheart.palink.core.file;

import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.vo.AgentVO;
import com.virtheart.palink.entity.vo.UserVO;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 头像读取侧的展开契约，纯 JUnit（不起 Spring：{@link AvatarView} 只是 {@link ObjectUrl} 外面的一层判断）。
 *
 * <p>两个 VO 的键名断言也放在这里，是因为"头像什么时候变成 URL"这件事只有这一个答案点：
 * 展开规则和对外形状要一起改才不脱节，拆到两个测试文件里反而会让其中一处被漏改。
 */
class AvatarViewTest {

    /** 运行期响应由 Spring Boot 装配的那个 mapper 序列化；键名只由 getter 决定，这里用裸 mapper 就够。 */
    private final ObjectMapper mapper = new JsonMapper();

    private final AvatarView view = new AvatarView(new ObjectUrl("https://oss.example.com", "cue"));

    @Test
    void key展成直链历史外链原样给() {
        assertThat(view.url("users/19/a.png")).isEqualTo("https://oss.example.com/cue/users/19/a.png");
        assertThat(view.url("https://oss.virtheart.com/cue/b.png")).isEqualTo("https://oss.virtheart.com/cue/b.png");
        assertThat(view.url(null)).isNull();
        assertThat(view.url("  ")).isNull();
    }

    /**
     * 回填脚本还没跑之前在库里真实存在的形态（{@code sql/migration/2026_10_06_avatar_not_null.sql} 第 2 步命中的就是
     * {@code IS NULL OR = ''}）：空串要和 null 一样给 null，不能给 {@code base + "/"} 那种能加载却 404 的垃圾地址。
     */
    @Test
    void 空串和null一样是无头像而不是垃圾URL() {
        assertThat(view.url("")).isNull();
        assertThat(view.url("\n\t ")).isNull();
    }

    /**
     * 外链这一分支的口径由 {@link AvatarKeys#isLegacyUrl} 定：只认 {@code http://} 与 {@code https://} 两个前缀。
     * 这里同时钉住"第三种形态"（老 COMMENT 里的应用内路径之类）现在的行为——按本桶 key 拼直链，
     * 与迁移脚本校验段 {@code *_junk_value} 那条注释说的"表现和 404 一样"一致，读取侧不额外兜底。
     */
    @Test
    void 外链判定跟着AvatarKeys的口径() {
        assertThat(view.url("http://oss.example.com/cue/c.png")).isEqualTo("http://oss.example.com/cue/c.png");
        assertThat(view.url("avatars/d.png")).isEqualTo("https://oss.example.com/cue/avatars/d.png");
    }

    /**
     * 协议头的大小写不参与判定：spec §2.3 的原话是「值以 {@code http} 开头就原样当 URL 返回」，
     * 迁移脚本第 0 步数这批历史行用的也是 {@code avatar LIKE 'http%'}（{@code utf8mb4_0900_ai_ci} 下大小写不敏感），
     * 两处口径得和端上真正拿到的地址一致。按字面量大小写敏感来判，{@code HTTPS://…} 会被数成"外链、会原样通过"，
     * 服务端却把它拼进桶地址；而回填脚本的第 2 步只改空值行，这种行会一直躺在库里——
     * 破图恰好出在 §2.3 这条兼容分支本来要保护的那批数据上。
     */
    @Test
    void 协议头大写一样当历史外链原样给() {
        assertThat(AvatarKeys.isLegacyUrl("HTTPS://oss.virtheart.com/cue/e.png")).isTrue();
        assertThat(view.url("HTTPS://oss.virtheart.com/cue/e.png"))
            .isEqualTo("HTTPS://oss.virtheart.com/cue/e.png");
    }

    /**
     * 端上按 {@code json['avatar']}、{@code json['nickname']} 这些键取值（{@code cue/lib/models/user.dart}），
     * 换成 VO 之后键名必须一个都不变——唯一允许的差别是少 {@code password} 这个键，以及头像值是完整 URL。
     */
    @Test
    @SuppressWarnings("unchecked")
    void UserVO序列化出来的键与实体一致且头像已是URL() {
        Map<String, Object> json = mapper.readValue(mapper.writeValueAsString(UserVO.of(alice(), view)), Map.class);

        assertThat(json).containsOnlyKeys("id", "username", "nickname", "avatar", "email", "phone",
            "status", "lastLoginTime", "createTime", "updateTime");
        assertThat(json).containsEntry("avatar", "https://oss.example.com/cue/users/19/a.png");
        assertThat(json).containsEntry("nickname", "阿丽");
    }

    /**
     * spec 的硬要求：响应不许带 {@code password}。实体这边故意装上散列，确认它在 VO 那一层就被丢掉
     * （以前靠实体上的 {@code @JsonIgnore} 挡，现在靠"根本没有这个字段"挡）。
     */
    @Test
    void 密码散列进不了UserVO的JSON() {
        User user = alice();
        user.setPassword("$2a$10$abcdefghijklmnopqrstuv");

        String json = mapper.writeValueAsString(UserVO.of(user, view));

        assertThat(json).doesNotContain("password").doesNotContain("2a$10");
    }

    /**
     * 回填还没跑的库里有 NULL 与空串两种空形态：响应里要给 null，端上才会画首字母占位，
     * 而不是画一张注定 404 的图。
     */
    @Test
    void 空头像在VO里是null() {
        User emptyAvatar = new User();
        emptyAvatar.setAvatar("");
        assertThat(UserVO.of(emptyAvatar, view).getAvatar()).isNull();
        assertThat(UserVO.of(new User(), view).getAvatar()).isNull();
        assertThat(AgentVO.of(new Agent(), view).getAvatar()).isNull();
    }

    /**
     * 归属信息（{@code userId}）不给端上：智能体本来就靠会话归属隔离，多回一个 id 只是递给别人
     * 一个可以拿去填别处请求的参数（{@code cue/lib/models/agent.dart} 也没读它）。
     */
    @Test
    @SuppressWarnings("unchecked")
    void AgentVO序列化出来的键里没有userId() {
        Map<String, Object> json = mapper.readValue(mapper.writeValueAsString(AgentVO.of(guide(), view)), Map.class);

        assertThat(json).containsOnlyKeys("id", "name", "avatar", "systemPrompt", "toolsAllow", "toolsDeny",
            "status", "createTime", "updateTime");
        assertThat(json).containsEntry("avatar", "https://oss.example.com/cue/users/19/agent.png");
    }

    private static User alice() {
        User user = new User();
        user.setId(19L);
        user.setUsername("alice");
        user.setNickname("阿丽");
        user.setAvatar("users/19/a.png");
        user.setEmail("alice@example.com");
        user.setPhone("13800000000");
        user.setStatus(1);
        user.setLastLoginTime(LocalDateTime.of(2026, 10, 6, 9, 30));
        user.setCreateTime(LocalDateTime.of(2026, 10, 1, 8, 0));
        user.setUpdateTime(LocalDateTime.of(2026, 10, 6, 9, 0));
        return user;
    }

    private static Agent guide() {
        Agent agent = new Agent();
        agent.setId(3L);
        agent.setUserId(19L);
        agent.setName("导航助手");
        agent.setAvatar("users/19/agent.png");
        agent.setSystemPrompt("带路");
        agent.setToolsAllow("maps");
        agent.setToolsDeny("shell");
        agent.setStatus("CREATED");
        agent.setCreateTime(LocalDateTime.of(2026, 10, 1, 8, 0));
        agent.setUpdateTime(LocalDateTime.of(2026, 10, 6, 9, 0));
        return agent;
    }
}
