package com.virtheart.palink.core.file;

import com.virtheart.palink.core.exception.BizException;
import lombok.extern.slf4j.Slf4j;
import net.coobird.thumbnailator.Thumbnails;
import net.coobird.thumbnailator.resizers.Resizers;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.Iterator;
import java.util.Locale;
import java.util.Set;

/**
 * 图片压缩：等比限宽到 {@link #MAX_WIDTH}，输出保持原格式，一次上传只产出一张图。
 *
 * <p>只管 jpg/jpeg/png。gif 重编码只剩第一帧（动画会没了），webp 是 JDK 的 ImageIO 根本没有解码器，
 * 所以这两类由调用方原样存字节，不进这里。
 *
 * <p>{@link Result} 的宽高是从编码结果的头信息里读回来的，不是本类算给 Thumbnailator 的目标值——
 * 后者只是建议，Thumbnailator 会自己重推并取整，直接报出去会让落库的尺寸和字节的真实尺寸差 1 像素。
 */
@Slf4j
public final class ImageCompressor {

    /** 压缩后的最大宽度（像素）。只卡宽度，长边与面积不设限。 */
    public static final int MAX_WIDTH = 1024;

    private static final float JPEG_QUALITY = 0.90F;

    private static final Set<String> HANDLED = Set.of("jpg", "jpeg", "png");

    private ImageCompressor() {
    }

    /**
     * 这个扩展名的图片要不要走压缩。
     *
     * @param ext 小写扩展名，不含点，可为 null
     * @return jpg/jpeg/png 返回 true
     */
    public static boolean handles(String ext) {
        return ext != null && HANDLED.contains(ext.toLowerCase(Locale.ROOT));
    }

    /**
     * 压缩一张图。
     *
     * <p>先走 Thumbnailator 的 InputStream 通道解一次——这条通道会按 EXIF 方向标转正
     * （{@code InputStreamImageSource} 里应用了 {@code ExifFilterUtils}），拿到的是"人眼看正的"尺寸。
     * 直接用 ImageIO 读会忽略方向标，横拍竖存的照片会被压成躺倒的。
     *
     * @param source 原始字节
     * @param ext    小写扩展名，决定输出格式
     * @return 压缩后的字节与真实宽高，扩展名原样带回
     * @throws BizException 图片解不开（字节损坏、格式与扩展名不符）或编码失败
     */
    public static Result compress(byte[] source, String ext) {
        if (!handles(ext)) {
            throw new BizException("不支持压缩的图片类型：" + ext);
        }
        BufferedImage oriented = decodeWithExif(source, ext);
        int width = oriented.getWidth();
        int height = oriented.getHeight();
        // 两个维度都钉死最小 1 像素：4096x1 这类极端长宽比等比到 1024 宽时高度不足半像素，
        // Math.round 得 0，而 Thumbnailator 对 0 尺寸抛的是 IllegalArgumentException（不是 IOException），
        // 会绕过下面那个 catch 一路到 GlobalExceptionHandler 变 500 —— 用户上传一张细长条不该拿到 500。
        int targetWidth = Math.max(1, Math.min(width, MAX_WIDTH));
        int targetHeight = Math.max(1, (int) Math.round((double) height * targetWidth / width));
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try {
            var builder = Thumbnails.of(oriented)
                .size(targetWidth, targetHeight)
                .keepAspectRatio(true)
                .resizer(Resizers.PROGRESSIVE);
            if ("png".equalsIgnoreCase(ext)) {
                builder.outputFormat("png").toOutputStream(out);
            } else {
                builder.outputFormat("jpg").outputQuality(JPEG_QUALITY).toOutputStream(out);
            }
        } catch (IOException e) {
            log.warn("图片重编码失败，扩展名={} 原图={}x{} 目标={}x{}", ext, width, height, targetWidth, targetHeight,
                e);
            throw new BizException("图片压缩失败，请换一张试试");
        }
        byte[] data = out.toByteArray();
        int[] trueSize = readTrueSize(data, ext);
        return new Result(data, trueSize[0], trueSize[1], ext);
    }

    /**
     * 只读图像头信息拿真实宽高，不重解整张位图。
     *
     * <p>为什么不能直接报 {@code targetWidth}/{@code targetHeight}：Thumbnailator 收到的是"建议尺寸"，
     * 它按 {@code min(targetWidth/宽, targetHeight/高)} 重推两个维度并各自取整，奇数宽（2049 这类普通照片）
     * 会差 1 像素。宽高是要落库的，必须以实际写出来的字节为准。
     *
     * @param data 刚编码出来的字节
     * @param ext  输出格式，只用于日志与错误信息
     * @return 长度为 2 的数组，依次是宽、高
     * @throws BizException 连头信息都读不出来，说明写出的字节本身就是坏的
     */
    private static int[] readTrueSize(byte[] data, String ext) {
        try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(data))) {
            Iterator<ImageReader> candidates = ImageIO.getImageReaders(input);
            if (!candidates.hasNext()) {
                log.warn("压缩结果读不出任何图片头信息，扩展名={} 字节数={}", ext, data.length);
                throw new BizException("图片压缩失败，请换一张试试");
            }
            ImageReader reader = candidates.next();
            try {
                // seekForwardOnly=false 让 reader 自己能回到 0（getImageReaders 探测过签名）；
                // ignoreMetadata=true 只看尺寸字段，位图不会被解码。
                reader.setInput(input, false, true);
                return new int[] {reader.getWidth(0), reader.getHeight(0)};
            } finally {
                reader.dispose();
            }
        } catch (IOException e) {
            log.warn("读压缩结果的真实尺寸失败，扩展名={} 字节数={}", ext, data.length, e);
            throw new BizException("图片压缩失败，请换一张试试");
        }
    }

    private static BufferedImage decodeWithExif(byte[] source, String ext) {
        try {
            return Thumbnails.of(new ByteArrayInputStream(source)).scale(1F).asBufferedImage();
        } catch (IOException e) {
            log.warn("图片解码失败，扩展名={} 字节数={}", ext, source.length, e);
            throw new BizException("图片读不出来，可能已损坏或不是 " + ext + " 格式");
        }
    }

    /**
     * 压缩结果。
     *
     * @param data   编码后的字节，落库大小以 {@code data.length} 为准
     * @param width  输出图真实宽度，读自 {@code data} 的头信息
     * @param height 输出图真实高度，读自 {@code data} 的头信息
     * @param ext    与输入一致的扩展名
     */
    public record Result(byte[] data, int width, int height, String ext) {
    }
}
