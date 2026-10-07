package com.virtheart.palink.core.sandbox;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * 多架构准入校验：读镜像的 registry index，确认 linux/amd64 与 linux/arm64 都在（spec §3.1）。
 *
 * <p>为什么是"准入校验"而不是"节点侧硬钉架构"：钉 architecture 会把调度限制死，
 * 而问题本身（单架构镜像在错架构节点上 exec format error）在起沙盒之前就能查出来，
 * 查出来还能把原因写明白。
 *
 * <p>判据按 os+architecture 匹配，不数条目数：buildx 默认会附 provenance/SBOM attestation，
 * 它的 platform 是 {os: unknown, architecture: unknown}（本机实测），数条目必然误判。
 *
 * <p>读不到 index 时放行并标 UNVERIFIED——这台机器和正式环境都不保证能出网到目标 registry，
 * 把"取不到"当"缺架构"会让整条开发链路起不了沙盒。
 *
 * <p>"读不到"包含"读到了但不是 index"：响应里一份 platform 都没有（反代的 HTML、单架构镜像的 manifest）
 * 就没有"缺哪个架构"的证据，仍算第三档。拒绝只留给"index 摆在这儿、里面确实少一个"这种可证明的情形。
 */
@Slf4j
@Component
public class ImageManifestChecker {

    /** 要求的架构，缺任一即拒绝。 */
    private static final Set<String> REQUIRED = Set.of("amd64", "arm64");

    private static final String DEFAULT_TAG = "latest";

    /** index 与 manifest list 两种 mediaType 都要声明，否则 registry 只给单架构 manifest。 */
    private static final String ACCEPT = "application/vnd.oci.image.index.v1+json,"
        + "application/vnd.docker.distribution.manifest.list.v2+json";

    /**
     * 镜像引用 -> index JSON 文本；取不到时抛运行时异常。
     * 真实实现里受检的 IO 失败会在接入缝口前包成 {@link UncheckedIOException}。
     */
    private final Function<String, String> indexFetcher;

    /** WARN 输出口子，测试断言"未校验这件事有没有被说出来"。 */
    private final Consumer<String> warner;

    public ImageManifestChecker() {
        this(ImageManifestChecker::fetchIndexAdapted, log::warn);
    }

    ImageManifestChecker(Function<String, String> indexFetcher, Consumer<String> warner) {
        this.indexFetcher = indexFetcher;
        this.warner = warner;
    }

    /**
     * @param allowed 是否放行
     * @param reason  放行原因（OK / UNVERIFIED）或拒绝原因（ARCH_MISSING: …）
     */
    public record Result(boolean allowed, String reason) {
    }

    /**
     * 校验一个镜像引用。
     *
     * <p>取 index 与解析 index 在同一条 try 里：注册表挂了时反代给的是 HTML、私有库给的是 401 的 body，
     * 那些都是"取不到能解析的 index"，与"网络不通"同一档结果；而本方法的契约是不抛——
     * 调用方（Task 13）在起 Pod 之前调它，任何异常都得先被翻译成一句能落 {@code stop_reason} 的话。
     *
     * @param imageRef 形如 {@code registry.example.com/ns/name:tag} 或 {@code name:tag}
     * @return 判定结果；任何异常都在内部吞掉并转成 UNVERIFIED
     */
    public Result check(String imageRef) {
        String indexed = withTag(imageRef);
        try {
            List<String> present = architectures(indexFetcher.apply(indexed));
            if (present.isEmpty()) {
                // 一份 platform 都没读到 = 手里那份根本不是 index：可能是反代的 HTML 错误页
                // （hutool 把它当 XML 解析成了 {"html":{…}}，实测不抛），也可能是单架构镜像的 manifest
                // （它没有 manifests 数组）。这两种都没法证明"缺哪个架构"，按第三档未校验放行；
                // 真按 ARCH_MISSING 拒绝，就是拿"看不见"当"不存在"——brief 判定表明令不许的那种。
                return unverified(indexed, "响应里没有任何 platform 条目，读到的不是 index");
            }
            List<String> missing = new ArrayList<>();
            for (String required : REQUIRED) {
                if (!present.contains("linux/" + required)) {
                    missing.add("linux/" + required);
                }
            }
            if (missing.isEmpty()) {
                return new Result(true, "OK");
            }
            return new Result(false, "ARCH_MISSING: 镜像 " + indexed + " 缺 " + String.join("、", missing)
                + "，现有 " + String.join("、", present));
        }
        // 只 catch 运行时异常是缝口形状的必然结果：Function 的 apply 不声明受检异常，
        // try 块里也就不可能抛出 IOException 来（写了反而编译不过）。真实的网络失败在
        // fetchIndexAdapted 里已经包成 UncheckedIOException，与非 200、解析失败同一处理。
        catch (RuntimeException ex) {
            // 用 toString 而不是 getMessage：NPE 的 message 是字面量 null，只取它就既丢了类型也丢了原因
            return unverified(indexed, ex.toString());
        }
    }

    /**
     * 第三档：取不到 / 读不懂 index 时放行，但必须把"没校验过"说出来——不写日志就等于偷偷放行。
     *
     * @param indexed 带 tag 的镜像引用
     * @param detail  取不到的具体样子（异常原文或"没有 platform 条目"）
     * @return 放行 + UNVERIFIED
     */
    private Result unverified(String indexed, String detail) {
        warner.accept("未能校验镜像 " + indexed + " 的架构（" + detail + "），按未校验放行");
        return new Result(true, "UNVERIFIED");
    }

    /**
     * 不带 tag 时按 latest 判：这是 Docker 的默认口径，也是 {@link #fetchIndex} 拆 name/tag 的前提。
     * 对 null/空串不做判定也不抛——把它交给取 index 那一步失败，结果仍是 UNVERIFIED。
     *
     * @param imageRef 原始镜像引用
     * @return 带 tag 的镜像引用
     */
    static String withTag(String imageRef) {
        if (imageRef == null || imageRef.isEmpty()) {
            return imageRef;
        }
        return imageRef.contains(":") ? imageRef : imageRef + ":" + DEFAULT_TAG;
    }

    /**
     * @param indexJson registry 返回的 index/manifest list JSON
     * @return 形如 {@code linux/amd64} 的平台列表；attestation 之类的 unknown 平台也在里面，由判据忽略
     */
    static List<String> architectures(String indexJson) {
        JSONArray manifests = JSONUtil.parseObj(indexJson).getJSONArray("manifests");
        List<String> platforms = new ArrayList<>();
        if (manifests == null) {
            return platforms;
        }
        for (Object item : manifests) {
            JSONObject platform = ((JSONObject) item).getJSONObject("platform");
            if (platform == null) {
                continue;
            }
            platforms.add(platform.getStr("os") + "/" + platform.getStr("architecture"));
        }
        return platforms;
    }

    /**
     * 真实取法接进缝口的适配层：{@link #fetchIndex} 按 JDK 的 HttpClient 声明 {@code throws IOException}，
     * 而 {@code Function<String,String>} 表达不了受检异常，故在这里就地包一层 {@link UncheckedIOException}。
     *
     * <p>包起来而不是吞掉：吞了（返回 null 或空串）等于把"取不到"报成"取到了一份空 index"，
     * 后面就只能按"缺架构"拒绝了，正是本类要避免的那一档误判。
     *
     * @param imageRef 带 tag 的镜像引用
     * @return index JSON 文本
     */
    private static String fetchIndexAdapted(String imageRef) {
        try {
            return fetchIndex(imageRef);
        }
        catch (IOException ex) {
            throw new UncheckedIOException(ex);
        }
    }

    /**
     * 真实取法：GET {@code /v2/<name>/manifests/<tag>}，匿名、10 秒超时、要求 200。
     *
     * <p>不带凭据是刻意的：需要凭据的私有镜像会返回 401，走 UNVERIFIED 分支放行并在日志里说明——
     * 而不是要求为沙箱镜像再配一份 registry secret。私有镜像的架构校验留给管理端补凭据时一起做。
     *
     * <p>这条取法的可用边界（本机 2026-10-08 实测，非推测）：匿名
     * {@code GET registry-1.docker.io/v2/library/python/manifests/3.12-slim} 返回 <b>401 UNAUTHORIZED</b>——
     * Docker Hub 连公开镜像的 manifest 都要 Bearer token，本期没做 token 交换（不在范围内）。
     * 所以对 Docker Hub 上的镜像，本方法一律落 UNVERIFIED；真判得出架构的是匿名可读的自建 registry
     * 与将来补上凭据的管理端。读日志的人别把"放行"当成"验过了"。
     *
     * @param imageRef 带 tag 的镜像引用
     * @return index JSON 文本
     * @throws IOException 网络失败；RuntimeException 是非 200
     */
    private static String fetchIndex(String imageRef) throws IOException {
        String[] parts = imageRef.split("/", 2);
        String host = parts.length == 2 && parts[0].contains(".") ? parts[0] : "registry-1.docker.io";
        String path = parts.length == 2 && parts[0].contains(".") ? parts[1] : imageRef;
        int colon = path.lastIndexOf(':');
        String name = colon > 0 ? path.substring(0, colon) : path;
        String tag = colon > 0 ? path.substring(colon + 1) : DEFAULT_TAG;
        if ("registry-1.docker.io".equals(host) && !name.contains("/")) {
            name = "library/" + name;      // Docker Hub 的官方镜像都在 library/ 下
        }
        URI uri = URI.create("https://" + host + "/v2/" + name + "/manifests/" + tag);
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build();
            HttpRequest request = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(10))
                .header("Accept", ACCEPT)
                .GET().build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() != 200) {
                throw new IllegalStateException("registry 返回 " + response.statusCode());
            }
            return response.body();
        }
        catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IOException("校验被中断", ex);
        }
    }
}
