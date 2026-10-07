package com.virtheart.palink.core.file;

import org.springframework.stereotype.Component;

/**
 * 头像字段的读取侧展开：库里的 key 变成能直接显示的 URL。
 *
 * <p>历史外链照原样返回，是为了在回填完成前不让那批头像变空白；等 spec §2.3 的外链全部迁进桶，
 * {@link AvatarKeys#isLegacyUrl} 这条分支连同它一起删掉。
 *
 * <p>拼 URL 这件事只在 {@link ObjectUrl#publicUrl} 里做一次，这里不碰 endpoint 与桶名：
 * 头像要换个直链形状，改的应该是 {@code ObjectUrl}，不是每个读取点。
 */
@Component
public class AvatarView {

    private final ObjectUrl objectUrl;

    public AvatarView(ObjectUrl objectUrl) {
        this.objectUrl = objectUrl;
    }

    /**
     * @param stored 头像列原值，可为 null 或空串
     * @return 可显示的 URL；无头像返回 null
     */
    public String url(String stored) {
        if (stored == null || stored.isBlank()) {
            return null;
        }
        return AvatarKeys.isLegacyUrl(stored) ? stored : objectUrl.publicUrl(stored);
    }
}
