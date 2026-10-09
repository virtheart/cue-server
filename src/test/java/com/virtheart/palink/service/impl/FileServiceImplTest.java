package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.StubObjectStore;
import com.virtheart.palink.entity.vo.FileVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockMultipartFile;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 上传链路的写入契约：对象键的形状、contentType 的出处、字节是否原样。
 *
 * <p>这里用 {@link StubObjectStore} 而不是真实现：这个类要钉的是 <b>FileService 交给存储的那一手</b>，
 * 而"七牛收不收、签名长什么样"属于存储实现，由探针与真机验，不该在单测里再去打网络。
 */
class FileServiceImplTest {

    private StubObjectStore store;
    private FileServiceImpl service;

    @BeforeEach
    void setUp() {
        store = new StubObjectStore();
        service = new FileServiceImpl(store);
    }

    private static byte[] png(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.RED);
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    /**
     * 原图进桶，不再压：字节必须与上传来的逐字相同。
     *
     * <p>这条断言是"压缩退役"的守门人——哪天有人在写入路上又接回一个重编码器，这里就会红。
     * 尺寸档改由读取侧的 {@code Rendition} 出，所以 {@code FileVO} 也不再带宽高。
     */
    @Test
    void 宽图原样落桶不重编码() throws IOException {
        byte[] source = png(2000, 1000);
        var file = new MockMultipartFile("file", "a.png", "image/png", source);

        FileVO vo = service.upload(19L, file);

        assertThat(vo.key()).startsWith("users/19/").endsWith(".png");
        assertThat(vo.size()).isEqualTo(source.length);
        assertThat(vo.contentType()).isEqualTo("image/png");
        // 响应里没有 url：桶私有，链接会过期，上传只交回 key——这条断言本身就是"URL 不许进库"的守门人
        assertThat(vo.toString()).doesNotContain("http");

        var written = store.lastWrite();
        assertThat(written.key()).isEqualTo(vo.key());
        assertThat(written.bytes()).isEqualTo(source);
    }

    /**
     * contentType 由服务端按扩展名定，<b>不照收客户端声明的那个</b>：这里故意把 png 声明成 text/html，
     * 落桶的仍必须是 image/png——否则等于在自己的域名上开存储型 XSS。
     */
    @Test
    void 客户端声明的type一律不信() throws IOException {
        byte[] source = png(8, 8);
        var file = new MockMultipartFile("file", "a.png", "text/html", source);

        FileVO vo = service.upload(19L, file);

        assertThat(vo.contentType()).isEqualTo("image/png");
        assertThat(store.lastWrite().contentType()).isEqualTo("image/png");
    }

    @Test
    void gif原样存() {
        byte[] source = {0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0};
        var file = new MockMultipartFile("file", "a.gif", "image/gif", source);

        FileVO vo = service.upload(19L, file);

        assertThat(vo.key()).endsWith(".gif");
        assertThat(vo.size()).isEqualTo(source.length);
        assertThat(store.lastWrite().bytes()).isEqualTo(source);
    }

    @Test
    void 白名单外的扩展名直接拒() {
        var file = new MockMultipartFile("file", "x.svg", "image/svg+xml", new byte[]{1});

        assertThatThrownBy(() -> service.upload(19L, file))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不支持的文件类型");
        assertThat(store.writes()).isEmpty();
    }

    /** 服务端自产的字节（注册默认头像）走同一条命名空间与同一次写入，也照样过白名单。 */
    @Test
    void 生成字节原样落桶() throws IOException {
        byte[] bytes = png(200, 200);

        String key = service.storeGenerated(19L, bytes, "png");

        assertThat(key).startsWith("users/19/").endsWith(".png");
        var written = store.lastWrite();
        assertThat(written.key()).isEqualTo(key);
        assertThat(written.contentType()).isEqualTo("image/png");
        assertThat(written.bytes()).isEqualTo(bytes);
    }

    @Test
    void 生成落桶同样只认白名单扩展名() {
        assertThatThrownBy(() -> service.storeGenerated(19L, new byte[]{1}, "svg"))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不支持的文件类型");
        assertThat(store.writes()).isEmpty();
    }
}
