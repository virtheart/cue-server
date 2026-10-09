package com.virtheart.palink.service;

import com.virtheart.palink.entity.vo.UsageTokensVO;

/**
 * Token 用量聚合：移动端 Tokens 页唯一的数据来源。
 *
 * <p>范围语义（契约冻结，三种取值）：{@code today} 从今天当地零点起；{@code 7d} 从 6 天前的
 * 当地零点起（含今天共 7 个自然日——"第一天不是今天早上，而是整段窗口的头一个零点"）；
 * {@code all} 不加时间条件。时间基于库里统一的 +08 墙上时间：应用把 JVM 默认时区、JDBC 会话时区
 * 与 Jackson 都设成同一个区（{@code palink.time-zone}），所以 Java 算出的"当地零点"
 * 与 {@code create_time} 可以直接比。
 *
 * <p>每个方法都带 {@code userId}（控制器从 Sa-Token 会话取）：统计的第一维度就是它，
 * 少一个参数就等于允许看到别人的用量。
 */
public interface UsageService {

    /**
     * 聚合当前用户的 token 用量。
     *
     * @param userId 当前登录用户 id
     * @param range  {@code today} / {@code 7d} / {@code all}；其他值（含缺失）一律 400
     * @return 总量与按智能体的拆分
     */
    UsageTokensVO tokens(Long userId, String range);
}
