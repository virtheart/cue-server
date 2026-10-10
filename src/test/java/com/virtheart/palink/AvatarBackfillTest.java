package com.virtheart.palink;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.core.file.DefaultAvatar;
import com.virtheart.palink.entity.User;
import com.virtheart.palink.service.UserService;
import jakarta.annotation.Resource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.springframework.boot.test.context.SpringBootTest;

import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 给存量用户补一张默认头像。<b>这是一把操作工具，不是一条回归测试</b>，所以默认不参与 {@code mvn test}：
 * 没有那个系统属性时整类跳过（{@link EnabledIfSystemProperty}）。
 *
 * <p>跑法（连的就是 {@code .env} 指向的那套库与桶，会真写数据、真往桶里放对象）：
 * <pre>
 * mvn -B test -Dtest=AvatarBackfillTest -Dpalink.backfill.avatar=true
 * </pre>
 * 这里的领取轮询是刻意停掉的（见类上那条 {@code poll-initial-delay-ms=86400000}）：本类补的是<b>真实用户</b>
 * 的头像，上下文里的轮询器却会顺带把真实用户的 QUEUED 任务领走、烧掉真实的模型调用，而这件事在本类输出里看不见。
 *
 * <p>为什么用测试类而不写个启动开关：这件事一辈子只跑一次（迁移之前建的那批账号），
 * 放进主代码就多一段永远冷着的分支、多一个能被误开的属性。放在测试目录里，
 * 它的生命周期和它该被看见的时机都对得上——迁移脚本第 2 步把 NULL 归成空串之后跑它。
 *
 * <p>三条口径各自有原因：
 * <ul>
 *   <li><b>只碰空头像的行</b>：所以可以重复执行，第二遍命中 0 行、什么都不改。</li>
 *   <li><b>不套事务</b>：一行一提交。中途第三方挂了或桶写不进，已经补好的不会跟着回滚，
 *       重跑只补剩下的那几行。</li>
 *   <li><b>只管用户</b>：Agent 的头像是人工挑或脚本传的资产，按名字生成一张像素图不是升级。</li>
 * </ul>
 *
 * <p>最后那条断言是这把工具唯一的"干完了"证据：只要有一行取不到图就让它红，
 * rc=0 才等于"每一行空头像现在都指向一个真实存在的对象"。
 */
@SpringBootTest(properties = {
    // 门控测试要的是"补头像"这件事，不是"整条链路跑起来"；
    // 轮询器留在这里会领走真实用户的任务，所以把首轮推迟到测试早就跑完之后
    "palink.sandbox.poll-initial-delay-ms=86400000",
    // 回收器（Task 14）是同一个口径的第二条 @Scheduled：它连的就是 .env 那个库，
    // 一轮扫描会去删真实用户正在跑的 Pod，所以同样推迟
    "palink.sandbox.poll-interval-ms=3600000",
    "palink.sandbox.reaper-interval-ms=3600000",
    // Task 10 的未决授权回收器（第三条 @Scheduled）：一轮 sweep 会把 .env 库里过期仍 PENDING 的授权
    // 翻成 EXPIRED 并去改那张卡，这里同样推迟
    "palink.confirm.reaper-interval-ms=3600000"
})
@EnabledIfSystemProperty(named = "palink.backfill.avatar", matches = "true")
class AvatarBackfillTest {

    @Resource
    private UserService userService;

    @Resource
    private DefaultAvatar defaultAvatar;

    @Test
    void 空头像的用户一人一张补齐() {
        List<User> blanks = userService.list(Wrappers.<User>lambdaQuery()
                .and(w -> w.isNull(User::getAvatar).or().eq(User::getAvatar, "")));
        System.out.println("待补用户数=" + blanks.size());

        List<String> failed = new ArrayList<>();
        for (User user : blanks) {
            String key = defaultAvatar.generate(user.getId(), user.getUsername());
            if (key.isEmpty()) {
                failed.add(user.getUsername());
                continue;
            }
            User patch = new User();
            patch.setId(user.getId());
            patch.setAvatar(key);
            userService.updateById(patch);
            System.out.println("已补 id=" + user.getId() + " username=" + user.getUsername() + " avatar=" + key);
        }

        assertThat(failed).as("这些用户的生成图取不到，头像仍是空的（重跑本类即可）").isEmpty();
    }
}
