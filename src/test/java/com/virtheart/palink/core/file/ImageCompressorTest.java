package com.virtheart.palink.core.file;

import org.junit.jupiter.api.Test;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

import static org.assertj.core.api.Assertions.assertThat;

class ImageCompressorTest {

    /** 造一张纯色 PNG。TYPE_INT_ARGB 保证 png 分支真的在走带 alpha 的路径。 */
    private static byte[] png(int width, int height) throws IOException {
        BufferedImage image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = image.createGraphics();
        g.setColor(Color.BLUE);
        g.fillRect(0, 0, width, height);
        g.dispose();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(image, "png", out);
        return out.toByteArray();
    }

    private static BufferedImage decode(byte[] data) throws IOException {
        return ImageIO.read(new ByteArrayInputStream(data));
    }

    @Test
    void 超宽图缩到1024并保持比例() throws IOException {
        var result = ImageCompressor.compress(png(2048, 1024), "png");

        assertThat(result.width()).isEqualTo(1024);
        assertThat(result.height()).isEqualTo(512);
        assertThat(decode(result.data()).getWidth()).isEqualTo(1024);
        assertThat(decode(result.data()).getHeight()).isEqualTo(512);
    }

    @Test
    void 窄图不放大但照样重编码() throws IOException {
        var result = ImageCompressor.compress(png(800, 600), "png");

        assertThat(result.width()).isEqualTo(800);
        assertThat(result.height()).isEqualTo(600);
        assertThat(decode(result.data()).getWidth()).isEqualTo(800);
    }

    /**
     * 奇数宽（>1024）是普通照片的常见情况，不是边角。
     *
     * <p>Thumbnailator 不照单收我们算的 targetWidth/targetHeight：它按
     * {@code min(targetWidth/宽, targetHeight/高)} 自己重推两个维度并各自取整，奇数宽会差 1 像素。
     * 这里断言的是"Result 报的数 == 字节实际解出来的数"，所以无论它往哪边取整都拦得住。
     */
    @Test
    void 奇数宽图报的是字节里真实的尺寸() throws IOException {
        var result = ImageCompressor.compress(png(2049, 1023), "png");
        BufferedImage decoded = decode(result.data());

        assertThat(result.width()).isEqualTo(decoded.getWidth());
        assertThat(result.height()).isEqualTo(decoded.getHeight());
        // 防"两个数一起错成同一个值"：宽度确实被卡进了 MAX_WIDTH
        assertThat(result.width()).isPositive().isLessThanOrEqualTo(ImageCompressor.MAX_WIDTH);
    }

    @Test
    void 输出扩展名跟输入一致() throws IOException {
        var result = ImageCompressor.compress(png(2048, 1536), "png");

        assertThat(result.ext()).isEqualTo("png");
        assertThat(decode(result.data()).getColorModel().getTransparency())
            .isEqualTo(java.awt.Transparency.TRANSLUCENT);
    }

    /**
     * 极端长宽比（4096x1 这类细长条，全景拼接与程序生成的图会出现）。
     *
     * <p>等比到宽 1024 时高度不足 0.5 像素，取整得 0；Thumbnailator 对 0 高度抛的是
     * IllegalArgumentException 而不是 IOException，会绕过 compress 里的两个 catch，
     * 落到 GlobalExceptionHandler 变成 500 加一条 ERROR 堆栈 —— 而用户侧只是一次正常上传。
     * 这里钉住"压成 1024x1、不抛"。
     *
     * <p>竖着的细长条（1x4096）走不到这条路：宽度没超 1024 时 targetWidth 就等于原宽、比例是 1，
     * 另一个维度原样保留，所以不必为它单开一条用例。
     */
    @Test
    void 极端长宽比压到最小1像素而不是抛异常() throws IOException {
        var result = ImageCompressor.compress(png(4096, 1), "png");
        BufferedImage decoded = decode(result.data());

        assertThat(decoded.getHeight()).isEqualTo(1);
        assertThat(decoded.getWidth()).isEqualTo(1024);
        assertThat(result.height()).isEqualTo(1);
        assertThat(result.width()).isEqualTo(1024);
    }

    @Test
    void 只接住能安全重编码的三种扩展名() {
        assertThat(ImageCompressor.handles("jpg")).isTrue();
        assertThat(ImageCompressor.handles("jpeg")).isTrue();
        assertThat(ImageCompressor.handles("png")).isTrue();
        assertThat(ImageCompressor.handles("gif")).isFalse();
        assertThat(ImageCompressor.handles("webp")).isFalse();
        assertThat(ImageCompressor.handles("pdf")).isFalse();
        assertThat(ImageCompressor.handles(null)).isFalse();
    }
}
