package com.virtheart.palink.entity.vo;

/**
 * 一次上传的结果。
 *
 * <p>没有宽高字段：图片原样存进桶，尺寸在取的时候按档现出（{@code Rendition}），服务端不再解码，
 * 所以给不出也不必给。gif/webp/文档本来也从来没被解过。
 *
 * @param key         对象键，含用户前缀；库里存的就是它，删除或覆盖也用它定位
 * @param size        落库后的字节数，格式化由端上按语言做
 * @param contentType 服务端按扩展名判定的类型，不是客户端声明的那个
 */
public record FileVO(String key, long size, String contentType) {
}
