package com.virtheart.palink.service;

import com.virtheart.palink.entity.vo.FileVO;
import org.springframework.web.multipart.MultipartFile;

/**
 * 对象存储的文件能力（RustFS，S3 兼容）。
 *
 * <p>桶是公有的——头像这类资源要能被直接引用，不该每次先去换临时签名。
 * 因此写入的对象键一律带 {@code users/{userId}/} 前缀：公有读解决"取"，前缀解决"谁的东西"，
 * 后续按用户清理与配额都只看这一段。
 */
public interface FileService {

    /**
     * 上传一个文件到当前用户名下。
     *
     * @param userId 归属用户，取自会话，不接受入参
     * @param file   multipart 文件，扩展名必须在白名单内
     * @return 对象键、可直接访问的公有地址、落库字节数与服务端判定的 contentType，图片另附真实宽高
     */
    FileVO upload(Long userId, MultipartFile file);

    /**
     * 服务端自己产出的字节落桶（默认头像这类），不经过 multipart。
     *
     * @param userId 归属用户
     * @param bytes  原样写入的字节，不做压缩
     * @param ext    扩展名（不带点），仍受白名单约束
     * @return 对象键
     */
    String storeGenerated(Long userId, byte[] bytes, String ext);
}
