package com.virtheart.palink.service.impl;

import com.virtheart.palink.core.exception.BizException;
import com.virtheart.palink.core.file.ImageCompressor;
import com.virtheart.palink.core.file.ObjectUrl;
import com.virtheart.palink.entity.vo.FileVO;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class FileServiceImplTest {

    private S3Client s3Client;
    private FileServiceImpl service;

    @BeforeEach
    void setUp() {
        s3Client = mock(S3Client.class);
        service = new FileServiceImpl(s3Client, new ObjectUrl("https://oss.example.com", "cue"));
        // bucket 是 @Value 字段注入，单测里没有 Spring 来填它；不填会拿 null 去建 PutObjectRequest。
        ReflectionTestUtils.setField(service, "bucket", "cue");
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
     * 一次 PUT 的实参快照：请求头 + 真正交给 S3 客户端的字节。
     */
    private record CapturedPut(PutObjectRequest request, byte[] body) {
    }

    /**
     * 抓 {@code s3Client.putObject} 那次调用的真实入参。
     *
     * <p>body 的字节必须读出来逐字比：{@code PutObjectRequest.contentLength()} 和 {@code FileVO.size()}
     * 是同一次重赋值后的同一个数组算出来的，光比这两个数是自证——PUT 递压缩前的字节、只把长度报成压缩后的，
     * 照样能过。AWS SDK v2 的 {@link RequestBody} 把内容藏在 {@code contentStreamProvider()} 后面，
     * 每次 {@code newStream()} 给一条新流，读完即关。
     *
     * @return 请求头与 body 字节
     * @throws IOException 读 body 流失败
     */
    private CapturedPut capturedPut() throws IOException {
        ArgumentCaptor<PutObjectRequest> request = ArgumentCaptor.forClass(PutObjectRequest.class);
        ArgumentCaptor<RequestBody> body = ArgumentCaptor.forClass(RequestBody.class);
        verify(s3Client).putObject(request.capture(), body.capture());
        byte[] bytes;
        try (InputStream stream = body.getValue().contentStreamProvider().newStream()) {
            bytes = stream.readAllBytes();
        }
        return new CapturedPut(request.getValue(), bytes);
    }

    @Test
    void 宽图先压到1024再落桶() throws IOException {
        byte[] source = png(2000, 1000);
        var file = new MockMultipartFile("file", "a.png", "image/png", source);

        FileVO vo = service.upload(19L, file);

        assertThat(vo.width()).isEqualTo(1024);
        assertThat(vo.height()).isEqualTo(512);
        assertThat(vo.size()).isGreaterThan(0);
        assertThat(vo.size()).isLessThan(source.length);
        assertThat(vo.key()).endsWith(".png");
        assertThat(vo.url()).isEqualTo("https://oss.example.com/cue/" + vo.key());

        CapturedPut put = capturedPut();
        assertThat(put.request().bucket()).isEqualTo("cue");
        assertThat(put.request().key()).startsWith("users/19/").isEqualTo(vo.key());
        assertThat(put.request().contentType()).isEqualTo("image/png");
        assertThat(put.request().contentLength()).isEqualTo(vo.size());
        // 长度先比，失败时是一行数字；逐字比才是真正的锁。
        assertThat(put.body()).hasSize((int) vo.size()).isNotEqualTo(source);
        // 基准是在测试里另跑一次真压缩器拿到的，不是从 mock 绕回来的：这条钉住「桶里躺着的是压缩后的字节」。
        assertThat(put.body()).isEqualTo(ImageCompressor.compress(source, "png").data());
    }

    @Test
    void gif原样存不重编码() throws IOException {
        byte[] source = {0x47, 0x49, 0x46, 0x38, 0x39, 0x61, 1, 0, 1, 0, 0};
        var file = new MockMultipartFile("file", "a.gif", "image/gif", source);

        FileVO vo = service.upload(19L, file);

        assertThat(vo.width()).isZero();
        assertThat(vo.height()).isZero();
        assertThat(vo.size()).isEqualTo(source.length);
        assertThat(vo.key()).endsWith(".gif");

        CapturedPut put = capturedPut();
        // spec §1.1「gif / webp → 原样存，一个字节都不碰」：递进客户端的字节要和上传来的逐字相同。
        assertThat(put.body()).isEqualTo(source);
        assertThat(put.request().bucket()).isEqualTo("cue");
        assertThat(put.request().key()).startsWith("users/19/").isEqualTo(vo.key());
        assertThat(put.request().contentType()).isEqualTo("image/gif");
        assertThat(put.request().contentLength()).isEqualTo(source.length);
    }

    @Test
    void 白名单外的扩展名直接拒() {
        var file = new MockMultipartFile("file", "x.svg", "image/svg+xml", new byte[]{1});

        assertThatThrownBy(() -> service.upload(19L, file))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不支持的文件类型");
    }

    /**
     * 服务端自己产出的字节（默认头像）走同一条命名空间与同一次 PUT，但<b>不进压缩器</b>：
     * Cravatar 给的是 200×200 的成品，重编码只会把 800 字节变成几千字节，还顺带把
     * retro 的调色板抖花。逐字比 body 就是这条的落点。
     */
    @Test
    void 生成字节原样落桶不压缩() throws IOException {
        byte[] bytes = png(200, 200);

        String key = service.storeGenerated(19L, bytes, "png");

        assertThat(key).startsWith("users/19/").endsWith(".png");
        CapturedPut put = capturedPut();
        assertThat(put.request().bucket()).isEqualTo("cue");
        assertThat(put.request().key()).isEqualTo(key);
        assertThat(put.request().contentType()).isEqualTo("image/png");
        assertThat(put.body()).isEqualTo(bytes);
    }

    /** 内部入口也不绕白名单：contentType 只从这张表里取，绕过去就等于在公有读桶上放行 svg。 */
    @Test
    void 生成落桶同样只认白名单扩展名() {
        assertThatThrownBy(() -> service.storeGenerated(19L, new byte[]{1}, "svg"))
            .isInstanceOf(BizException.class)
            .hasMessageContaining("不支持的文件类型");
    }
}
