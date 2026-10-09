package com.virtheart.palink.core.file;

import com.virtheart.palink.entity.Agent;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.entity.vo.AgentVO;
import com.virtheart.palink.entity.vo.UserVO;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.json.JsonMapper;

import java.time.Duration;
import java.time.LocalDateTime;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 头像读取侧的展开契约，纯 JUnit（不起 Spring：{@link AvatarView} 只是 {@link ObjectStore} 上面的一层判空）。
 *
 * <p>两个 VO 的键名断言也放在这里，是因为"头像什么时候变成一条会过期的地址"这件事只有这一个答案点：
 * 展开规则和对外形状要一起改才不脱节，拆到两个测试文件里反而会让其中一处被漏改。
 */
class AvatarViewTest {

    /** 运行期响应由 Spring Boot 装配的那个 mapper 序列化；键名只由 getter 决定，这里用裸 mapper 就够。 */
    private final ObjectMapper mapper = new JsonMapper();

    private final StubObjectStore store = new StubObjectStore();

    /** 7 天 = 604800 秒，替身把档位与有效期都拼进地址，所以"头像用哪一档、签多久"在这里是被断言的。 */
    private final AvatarView view = new AvatarView(store, properties(Duration.ofDays(7)));

    @Test
    void key展成带档位与有效期的地址() {
        assertThat(view.url("users/19/a.png")).isEqualTo("https://oss.example.com/cue/users/19/a.png?imageView2/2/w/216/format/webp&e=604800");
        assertThat(view.url("system/avatars/coder.png"))
            .isEqualTo("https://oss.example.com/cue/system/avatars/coder.png?imageView2/2/w/216/format/webp&e=604800");
        assertThat(view.url(null)).isNull();
        assertThat(view.url("  ")).isNull();
    }

    /**
     * 空串要和 null 一样给 null：端上据此画首字占位。给 {@code base + "/"} 那种能加载却 404 的地址，
     * 界面会显示成"这张图坏了"，而事实是这个人没头像。
     */
    @Test
    void 空串和null一样是无头像而不是垃圾URL() {
        assertThat(view.url("")).isNull();
        assertThat(view.url("\n\t ")).isNull();
        assertThat(view.key("")).isNull();
        assertThat(view.key(null)).isNull();
    }

    /**
     * key 与 url 必须成对给出，且走同一个判空口径。
     *
     * <p>端上的图片盘缓存是按 key 记的：地址每次响应都不同，拿地址当缓存键就等于每次冷启动重下一遍，
     * 而这条链接本身没法当身份用。少回一个 key，缓存就静默失效——所以它和 url 一样是契约的一部分。
     */
    @Test
    void key与url同口径成对出现() {
        assertThat(view.key("users/19/a.png")).isEqualTo("users/19/a.png");
        assertThat(view.key(null)).isNull();
    }

    /**
     * 端上按 {@code json['avatar']}、{@code json['nickname']} 这些键取值（{@code cue/lib/models/user.dart}），
     * 换成 VO 之后原有键名必须一个都不变——差别只有两处：少 {@code password}，头像多配一个 {@code avatarKey}。
     */
    @Test
    @SuppressWarnings("unchecked")
    void UserVO序列化出来的键与实体一致且头像已是地址() {
        Map<String, Object> json = mapper.readValue(mapper.writeValueAsString(UserVO.of(alice(), view)), Map.class);

        assertThat(json).containsOnlyKeys("id", "username", "nickname", "avatar", "avatarKey", "email", "phone",
            "status", "lastLoginTime", "createTime", "updateTime");
        assertThat(json).containsEntry("avatar", "https://oss.example.com/cue/users/19/a.png?imageView2/2/w/216/format/webp&e=604800");
        assertThat(json).containsEntry("avatarKey", "users/19/a.png");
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
     * 库里空头像有 NULL 与空串两种形态：响应里都要给 null，端上才会画首字母占位，
     * 而不是画一张注定打不开的图。
     */
    @Test
    void 空头像在VO里是null() {
        User emptyAvatar = new User();
        emptyAvatar.setAvatar("");
        assertThat(UserVO.of(emptyAvatar, view).getAvatar()).isNull();
        assertThat(UserVO.of(emptyAvatar, view).getAvatarKey()).isNull();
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

        assertThat(json).containsOnlyKeys("id", "name", "avatar", "avatarKey", "systemPrompt", "gender", "age",
            "persona", "likes", "toolsAllow", "toolsDeny", "status", "createTime", "updateTime");
        assertThat(json).containsEntry("avatar", "https://oss.example.com/cue/users/19/agent.png?imageView2/2/w/216/format/webp&e=604800");
        assertThat(json).containsEntry("avatarKey", "users/19/agent.png");
    }

    /**
     * 自我设定四字段是 {@code AgentVO.of} 里那四行拷进去的，独立成一条用例：
     *
     * <p>为什么不跟着上面那条"键里没有 userId"——键集断言只看键在不在，少拷一行时键照旧在、值是 null，
     * 端上读到 undefined 而测试全绿；真要删掉 userId 那条的人，顺手就会把这几行唯一的证明一起删了。
     * 四个值也在这条里自己种：共享 fixture 被谁裁剪时，这条证明不该跟着没。
     */
    @Test
    @SuppressWarnings("unchecked")
    void 自我设定四字段由of方法带进响应() {
        Agent agent = guide();
        agent.setGender("FEMALE");
        agent.setAge(28);
        agent.setPersona("话少，但交代的事会做完");
        agent.setLikes("手冲咖啡,深夜写代码");

        Map<String, Object> json = mapper.readValue(mapper.writeValueAsString(AgentVO.of(agent, view)), Map.class);

        assertThat(json).containsEntry("gender", "FEMALE").containsEntry("age", 28)
            .containsEntry("likes", "手冲咖啡,深夜写代码")
            .containsEntry("persona", "话少，但交代的事会做完");
    }

    private static StorageProperties properties(Duration avatarTtl) {
        StorageProperties properties = new StorageProperties();
        properties.setAvatarTtl(avatarTtl);
        properties.setContentTtl(Duration.ofHours(1));
        return properties;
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
