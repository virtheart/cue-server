package com.virtheart.palink.core.file;

import com.virtheart.palink.core.exception.BizException;

import java.util.Locale;

/**
 * 头像字段允许的两种值：本桶的对象 key，和历史遗留的完整 URL。
 *
 * <p>写入只认 key。登录后还要求前缀是 {@code users/{操作者userId}/}——否则一个人可以借头像
 * 探到别人对象的存在与大小；注册时还没有 userId，只能先校形状，归属交给登录后的更新去管。
 * URL 形态只出现在回填完成之前的旧数据里：读取侧认它，写入侧不认。
 *
 * <p>这里校的是<b>形状 + 归属前缀，不校验对象是否存在</b>：{@code users/19/whatever} 只要落在
 * {@code users/19/} 下就能通过，既证明不了这个 key 出自 {@code /file/upload}，也不去桶里查这个对象。
 * 前端本来就只能拿到 {@code /file/upload} 回来的 key，服务端不再重复探测存在性（那要多一次 HEAD 往返）。
 */
public final class AvatarKeys {

    private AvatarKeys() {
    }

    /**
     * 注册入口的头像校验：只校形状。
     *
     * @param value 待写入的头像值
     * @return 去掉首尾空白后的 key
     * @throws BizException 空值、不以 {@code users/} 开头、含路径穿越，或是个外链
     */
    public static String requireUploaded(String value) {
        String trimmed = trimOrReject(value, "头像必须先通过 /file/upload 上传");
        if (!trimmed.startsWith("users/")) {
            throw new BizException("头像必须先通过 /file/upload 上传");
        }
        return trimmed;
    }

    /**
     * 登录后的写入校验：形状之外还要求前缀属于<b>操作者</b>。
     *
     * <p>{@code userId} 是当前登录、发起这次写入的那个人（控制层从 Sa-Token 会话取），<b>不一定是被写那一行的 id</b>：
     * 管理员替 19 号改头像时行是 19、{@code userId} 是管理员自己，因为 {@code /file/upload} 按调用者分命名空间，
     * 管理员手上只有 {@code users/{自己的id}/} 下的 key。校目标行的命名空间会让这条写入永远过不去。
     *
     * @param value  待写入的头像值
     * @param userId 操作者（当前登录用户）的 id，key 必须落在它的 {@code users/{userId}/} 命名空间下
     * @return 去掉首尾空白后的 key
     * @throws BizException 空值、含路径穿越，或前缀不是操作者本人
     */
    public static String requireOwned(String value, Long userId) {
        String trimmed = trimOrReject(value, "头像必须是本人上传得到的对象 key");
        if (!trimmed.startsWith("users/" + userId + "/")) {
            throw new BizException("头像必须是本人上传得到的对象 key");
        }
        return trimmed;
    }

    /**
     * 这个值是历史外链吗（回填完成前需要兼容读取）。
     *
     * <p>协议头<b>不分大小写</b>：spec §2.3 写的是「值以 {@code http} 开头就原样当 URL 返回」，
     * 迁移脚本第 0 步数这批行用的 {@code avatar LIKE 'http%'} 在 {@code utf8mb4_0900_ai_ci} 下同样不分大小写
     * （{@code HTTPS://} 也算进去），而第 2 步的回填只命中空值行、不会改写它们——判定若按字面量大小写敏感，
     * 预检报出的行数就和服务端真正渲染出来的地址对不上，那行头像会拼成 {@code 本桶地址/HTTPS://…} 的坏地址。
     * 大小写只放进协议头，认的仍是 {@code http://} / {@code https://} 整段前缀（不是松散的 {@code http} 开头，
     * 免得 {@code httpx://…} 之类也放行），无协议头的 {@code /avatar/x.png} 依旧走 key 那条路。
     * 口径参照 {@code ImageCompressor.handles}：小写化统一用 {@link Locale#ROOT}，不受区域设置影响。
     *
     * @param value 头像字段原值，可为 null
     * @return 以 http/https 打头（协议头大小写均可）返回 true
     */
    public static boolean isLegacyUrl(String value) {
        if (value == null) {
            return false;
        }
        String lowered = value.toLowerCase(Locale.ROOT);
        return lowered.startsWith("http://") || lowered.startsWith("https://");
    }

    private static String trimOrReject(String value, String message) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.contains("..")) {
            throw new BizException(message);
        }
        return trimmed;
    }
}
