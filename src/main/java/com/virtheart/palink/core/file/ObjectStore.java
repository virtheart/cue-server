package com.virtheart.palink.core.file;

import java.time.Duration;

/**
 * 对象存储的两个动作：写入一个对象，签一条带有效期与尺寸档的读取链接。
 *
 * <p>为什么要有这一层：桶是私有的，"对象 key 怎么变成一个能打开的地址"按厂商就不一样（原生下载凭证与
 * S3 预签名是两套签名），但<b>调用点不该因此分叉</b>——头像、聊天图、内置默认图三条读取路都只需要
 * "给我这条 key 的可用链接"。换厂商时改的是实现类与配置，不是每个 VO。
 *
 * <p>只有这两个动作，没有删除与列表：现在没有任何调用方需要它们，留接口位不等于留代码。
 */
public interface ObjectStore {

    /**
     * 写入一个对象，同 key 覆盖写（内置资源的幂等就靠这一点）。
     *
     * @param key         对象键，不含前导斜杠，如 {@code system/avatars/coder.png}
     * @param bytes       对象字节，原样存：尺寸的事交给读取时的 {@link Rendition}
     * @param contentType 服务端判定的类型，不是客户端声明的那个
     * @throws com.virtheart.palink.core.exception.BizException 写入失败，提示可重试
     */
    void put(String key, byte[] bytes, String contentType);

    /**
     * 签一条读取链接。
     *
     * <p>返回值<b>不可长期保存</b>：每次调用都可能给出不同字符串，过期后一律 401/403。所以它只能出现在响应里，
     * 不能进库、不能进端上的持久化——这也正是库里只存 key 的原因。
     *
     * @param key       对象键
     * @param ttl       有效期
     * @param rendition 想要的那一档尺寸；非图片对象必须用 {@link Rendition#ORIGINAL}
     * @return 可直接放进 img src 的带签名地址
     */
    String accessUrl(String key, Duration ttl, Rendition rendition);
}
