package com.virtheart.palink.core.file;

/**
 * 取图时想要的尺寸档。
 *
 * <p>档位由服务端定死，<b>处理参数不接受客户端传值</b>：一旦让端上拼 {@code imageView2} 的宽高，
 * 计费（按原图大小计量）、缓存键和异常路径就都交给了外部输入，而这三样都没有办法在请求里验。
 *
 * <p>{@link #ORIGINAL} 不只是"大图档"，它还是<b>非图片对象的唯一合法档</b>：pdf/docx/txt 上挂任何
 * 图片处理算子都会让七牛返回处理错误。动图（gif）也不该挂——同步处理会把它拍成静帧，动画就没了。
 * 这一层由 {@code QiniuObjectStore} 按扩展名兜住，调用方传错档不会毁图。
 */
public enum Rendition {

    /**
     * 头像档：够 72 逻辑像素在 3x 屏上显示（72×3=216）。
     *
     * <p>带 {@code format/webp} 是有数据的：同一张 770×770 素材出 216 宽，保 PNG 是 36 KB，
     * 转 webp 是 5.6 KB——省十分之六的字节，而外网流量是这套链路里唯一按量付费的大头。
     * 素材带 alpha（JPEG 会把透明底填黑），所以不能转 JPEG。webp 静态图要求 iOS 14 起，
     * 现阶段只有安卓真机，等做 iOS 时要把最低版本钉到 14。
     */
    THUMB("imageView2/2/w/216/format/webp"),

    /** 聊天图档：覆盖 3x 手机屏宽（约 1290 物理像素），取整到 1280，同样转 webp。 */
    PREVIEW("imageView2/2/w/1280/format/webp"),

    /** 原图：文档类，以及以后可能的全屏看图。 */
    ORIGINAL(null);

    /** 挂在下载链接上的处理串；null 表示不做处理。 */
    private final String fop;

    Rendition(String fop) {
        this.fop = fop;
    }

    public String fop() {
        return fop;
    }
}
