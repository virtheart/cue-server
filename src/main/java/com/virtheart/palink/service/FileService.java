package com.virtheart.palink.service;

import com.virtheart.palink.entity.vo.FileVO;
import org.springframework.web.multipart.MultipartFile;

/**
 * 对象存储的文件能力：把字节收进来，还给一个对象 key。
 *
 * <p>桶是私有的，所以这里<b>不回访问地址</b>——上传响应里放一条会过期的链接，等于在契约上暗示
 * "这个字符串可以存起来"，而它恰恰最不该被存。取图的地址由读取侧现签：头像走
 * {@code AvatarView}，聊天图片与文件走消息出口，内置默认头像走 {@code BuiltinAvatarService}。
 *
 * <p>写入的对象键一律带 {@code users/{userId}/} 前缀：私有解决"取不到别人的东西"，
 * 前缀解决"谁的东西"，后续按用户清理与配额都只看这一段。
 */
public interface FileService {

    /**
     * 上传一个文件到当前用户名下。
     *
     * @param userId 归属用户，取自会话，不接受入参
     * @param file   multipart 文件，扩展名必须在白名单内
     * @return 对象键、字节数与服务端判定的 contentType；原样入库，尺寸在取的时候按档出
     */
    FileVO upload(Long userId, MultipartFile file);

    /**
     * 服务端自己产出的字节落桶（注册默认头像这类），不经过 multipart。
     *
     * @param userId 归属用户
     * @param bytes  原样写入的字节
     * @param ext    扩展名（不带点），仍受白名单约束
     * @return 对象键
     */
    String storeGenerated(Long userId, byte[] bytes, String ext);
}
