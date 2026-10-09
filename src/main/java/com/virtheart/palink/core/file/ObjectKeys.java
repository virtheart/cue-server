package com.virtheart.palink.core.file;

import com.virtheart.palink.core.exception.BizException;

import java.util.function.Predicate;

/**
 * 客户端提交的<b>对象 key</b>能长什么样：本用户命名空间下的 key，或已登记的系统内置 key。
 *
 * <p>头像列与聊天里 IMAGE/FILE 的 content 共用这一条口径——两处都是"端上递一个 key 进来"，
 * 分两套规则等着漂移的事实在太多，所以只在这一处校。
 *
 * <p>一律不认 URL：桶是私有的，链接会过期，把链接写进库等于埋一颗定时失效的数据。
 *
 * <p>{@code users/} 那一路校的是<b>形状 + 归属前缀，不校验对象是否存在</b>：{@code users/19/whatever}
 * 只要落在 {@code users/19/} 下就能通过，既证明不了这个 key 出自 {@code /file/upload}，也不去桶里查这个对象。
 * 前端本来就只能拿到 {@code /file/upload} 回来的 key，服务端不再重复探测存在性（那要多一次 HEAD 往返）。
 * {@code system/} 那一路查表是因为数据就在 MySQL，一次查询而已，防的正是有人自己拼 {@code system/} 前缀
 * 去引用一个没发布过的对象。
 */
public final class ObjectKeys {

    /** 系统内置头像的 key 前缀，由 {@code /init} 上传，文件名固定，覆盖写幂等。 */
    public static final String BUILTIN_PREFIX = "system/avatars/";

    private ObjectKeys() {
    }

    /**
     * 建号入口的头像校验：本人的 key 或<b>已登记的</b>系统内置 key。
     *
     * <p>这时还没有 {@code userId}，所以只能校形状 + 内置段查表；内置段查表是因为 `/init` 不给管理员
     * 传头像时要用平台自带的图填，而不是去第三方生成一张。
     *
     * @param value             待写入的 key
     * @param builtinRegistered 判断某个 {@code system/avatars/} 下的 key 是否真在内置头像表里
     * @return 去掉首尾空白后的 key
     * @throws BizException 空值、含路径穿越、既不以 {@code users/} 打头也不是已登记的内置 key
     */
    public static String requireUploadedOrBuiltin(String value, Predicate<String> builtinRegistered) {
        String trimmed = trimOrReject(value, "头像必须先通过 /file/upload 上传，或选用系统内置头像");
        if (trimmed.startsWith(BUILTIN_PREFIX)) {
            if (!builtinRegistered.test(trimmed)) {
                throw new BizException("系统内置头像里没有这个 key：" + trimmed);
            }
            return trimmed;
        }
        if (!trimmed.startsWith("users/")) {
            throw new BizException("头像必须先通过 /file/upload 上传，或选用系统内置头像");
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
     * @param value  待写入的 key
     * @param userId 操作者（当前登录用户）的 id，key 必须落在它的 {@code users/{userId}/} 命名空间下
     * @return 去掉首尾空白后的 key
     * @throws BizException 空值、含路径穿越，或前缀不是操作者本人
     */
    public static String requireOwned(String value, Long userId) {
        String trimmed = trimOrReject(value, "必须是本人上传得到的对象 key");
        if (!trimmed.startsWith("users/" + userId + "/")) {
            throw new BizException("必须是本人上传得到的对象 key");
        }
        return trimmed;
    }

    /**
     * 智能体头像的写入校验：本人的 key 或<b>已登记的</b>系统内置 key，两种都放行。
     *
     * <p>用户头像不走这里——那是"我长什么样"，引用平台默认图没有意义，仍然只认 {@code users/{userId}/}。
     *
     * @param value             待写入的 key
     * @param userId            操作者（当前登录用户）的 id
     * @param builtinRegistered 判断某个 {@code system/avatars/} 下的 key 是否真在内置头像表里
     * @return 去掉首尾空白后的 key
     * @throws BizException 空值、含路径穿越、前缀既不属于操作者也不是内置段，或内置段里查不到这个 key
     */
    public static String requireOwnedOrBuiltin(String value, Long userId, Predicate<String> builtinRegistered) {
        String trimmed = trimOrReject(value, "必须是本人上传得到的对象 key 或系统内置头像");
        if (trimmed.startsWith(BUILTIN_PREFIX)) {
            if (!builtinRegistered.test(trimmed)) {
                throw new BizException("系统内置头像里没有这个 key：" + trimmed);
            }
            return trimmed;
        }
        if (!trimmed.startsWith("users/" + userId + "/")) {
            throw new BizException("必须是本人上传得到的对象 key 或系统内置头像");
        }
        return trimmed;
    }

    private static String trimOrReject(String value, String message) {
        String trimmed = value == null ? "" : value.trim();
        if (trimmed.isEmpty() || trimmed.contains("..")) {
            throw new BizException(message);
        }
        return trimmed;
    }
}
