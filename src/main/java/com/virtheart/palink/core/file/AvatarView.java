package com.virtheart.palink.core.file;

import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 头像字段的读取侧展开：库里的 key 变成一条带有效期的可显示地址。
 *
 * <p>桶是私有的，所以这里给出的链接<b>会过期</b>——它只能待在响应里，不能被写进任何库或端上的持久化。
 * 端上要把这张图的缓存键用对象 key（不是这条链接）来记，否则每次响应都是新字符串，盘缓存永远命不中。
 *
 * <p>"key 怎么变成地址"只在 {@link ObjectStore#accessUrl} 一处，这里不碰 endpoint、桶名与签名规则：
 * 换存储厂商要改的是实现类与配置，不是每个读取点。
 */
@Component
public class AvatarView {

    private final ObjectStore objectStore;

    private final Duration avatarTtl;

    public AvatarView(ObjectStore objectStore, StorageProperties properties) {
        this.objectStore = objectStore;
        this.avatarTtl = properties.getAvatarTtl();
    }

    /**
     * @param stored 头像列原值，可为 null 或空串
     * @return 可显示的带签名地址；无头像返回 null
     */
    public String url(String stored) {
        if (isBlank(stored)) {
            return null;
        }
        return objectStore.accessUrl(stored, avatarTtl, Rendition.THUMB);
    }

    /**
     * 同一个"无头像"口径下的对象 key，跟着地址一起回给端上。
     *
     * <p>端上要用它当图片缓存的键：地址每次响应都不同，拿地址当键的话盘缓存永远命不中，
     * 只有 key 是稳定的。
     *
     * @param stored 头像列原值，可为 null 或空串
     * @return 对象 key；无头像返回 null
     */
    public String key(String stored) {
        return isBlank(stored) ? null : stored;
    }

    private static boolean isBlank(String stored) {
        return stored == null || stored.isBlank();
    }
}
