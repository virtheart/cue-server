package com.virtheart.palink.entity.vo;

/**
 * 一次上传的结果。
 *
 * @param key         对象键，含用户前缀；库里存的就是它，删除或覆盖也用它定位
 * @param url         可直接放进 img src 的公有访问地址（桶已放开匿名 GetObject）
 * @param size        落库后的字节数（压过的图就是压完的大小），格式化由端上按语言做
 * @param width       压缩那一路读到的图片宽度（jpg/jpeg/png）；0 表示"服务端没给出尺寸"，
 *                    不是"这张图宽 0"——gif/webp 也是图片，只是不被解码，端上按下载到的结果自己排版
 * @param height      同上，压缩那一路读到的图片高度；0 同样只表示"没读到"
 * @param contentType 服务端按扩展名判定的类型，不是客户端声明的那个
 */
public record FileVO(String key, String url, long size, int width, int height, String contentType) {
}
