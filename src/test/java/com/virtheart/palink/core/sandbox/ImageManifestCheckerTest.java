package com.virtheart.palink.core.sandbox;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;

/**
 * 架构校验的三档结果都要单独钉，尤其是"读不到就放行"这一档——
 * 它最容易被顺手写成"读不到就拒绝"，那样本机（读不到目标 registry 的 index：没网、私有库、
 * 本地 build 出来的 tag，实测连匿名打 Docker Hub 都是 401）就永远起不了沙盒；
 * 也最容易被写成"读不到就当成有"，那等于没有这道校验。
 *
 * <p>第三档只管"真的看不见"（HTML 错误页、401 的 body、空 index、读不懂的响应）。
 * <b>单架构镜像的 manifest 不属于这一档</b>（Ruling 36）：那份响应带内就说清了"至多一个架构"，
 * linux/amd64 与 linux/arm64 必缺其一，属可证明的拒绝——把它划进看不见，这道校验恰好在
 * "人手 docker build && docker push"这个 spec §3.1 点名的场景上永久失效。两条都有实测响应体兜着。
 *
 * <p>注册表访问用注入的函数口子（{@code Function<String,String> indexFetcher}）：
 * 单测喂 fixture 字符串，不碰网络。真实实现用 JDK HttpClient 走 registry 的 /v2/&lt;name&gt;/manifests/&lt;tag&gt;。
 */
class ImageManifestCheckerTest {

    private static final String TWO_ARCH = """
        {"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[
          {"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:aaa",
           "platform":{"os":"linux","architecture":"amd64"}},
          {"mediaType":"application/vnd.oci.image.manifest.v1+json","digest":"sha256:bbb",
           "platform":{"os":"linux","architecture":"arm64"}},
          {"mediaType":"application/vnd.oci.attestation.v1+json","digest":"sha256:ccc",
           "platform":{"os":"unknown","architecture":"unknown"}}
        ]}""";

    private static final String AMD64_ONLY = """
        {"schemaVersion":2,"manifests":[
          {"digest":"sha256:aaa","platform":{"os":"linux","architecture":"amd64"}}
        ]}""";

    /** buildx 默认附带的 provenance/SBOM attestation：platform 是 {unknown, unknown}，本机实测。 */
    private static final String AMD64_PLUS_ATTESTATION = """
        {"schemaVersion":2,"manifests":[
          {"digest":"sha256:aaa","platform":{"os":"linux","architecture":"amd64"}},
          {"digest":"sha256:ccc","platform":{"os":"unknown","architecture":"unknown"}}
        ]}""";

    /**
     * <b>真实响应体</b>：`docker buildx imagetools inspect --raw sonatype/nexus3:3.48.0`（2026-10-08 实测，
     * layers 只留两条，键与结构原样）。人手 `docker build && docker push` 出来的 tag 就是这一份——
     * 它<b>没有 manifests 数组</b>，schemaVersion 与 config 都在，是镜像 manifest 而不是 index。
     * 这一份正是 spec §3.1 要拦的那个镜像，把它划进"看不见"等于这道闸门在最该生效的场景上永久失效。
     */
    private static final String SINGLE_ARCH_MANIFEST = """
        {"schemaVersion":2,"mediaType":"application/vnd.docker.distribution.manifest.v2+json",
         "config":{"mediaType":"application/vnd.docker.container.image.v1+json","size":15077,
                   "digest":"sha256:00059a921e5d65eb5b86d175108c202685e3a0f70172a326432487e2d2e706d9"},
         "layers":[{"mediaType":"application/vnd.docker.image.rootfs.diff.tar.gzip","size":36939028,
                    "digest":"sha256:2562ea2dcfe3d1cb3af0e314555ac9a1b44707922b7950bb473b096783fb46fb"},
                   {"mediaType":"application/vnd.docker.image.rootfs.diff.tar.gzip","size":149,
                    "digest":"sha256:2a1e157e54e0ef2101965150054c2e0"}]}""";

    /**
     * 同一个形态、config 里就带着 os 与 architecture 的一份（OCI 早期草案与 docker schema2 允许这么写）。
     * 内联样例，不是实测响应；它钉的是"能点名就必须点名"这条消息要求，别当成真实 registry 的形状。
     */
    private static final String SINGLE_ARCH_MANIFEST_NAMING_ARCH = """
        {"schemaVersion":2,"mediaType":"application/vnd.oci.image.manifest.v1+json",
         "config":{"mediaType":"application/vnd.oci.image.config.v1+json","digest":"sha256:ddd",
                   "os":"linux","architecture":"amd64"},"layers":[{"digest":"sha256:eee"}]}""";

    @Test
    void 两种架构都在时放行() {
        ImageManifestChecker checker = checker(image -> TWO_ARCH);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isTrue();
        // 放行也得分清是"验过了"还是"没验过"：这里必须是 OK
        assertThat(result.reason()).isEqualTo("OK");
    }

    @Test
    void 缺arm64时拒绝并说清缺哪个() {
        ImageManifestChecker checker = checker(image -> AMD64_ONLY);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("arm64");
    }

    /**
     * "有两条 entries"不等于"有两个架构"：按条目数判的实现会在这条上放行一个单架构镜像，
     * 而它正是要防的 exec format error。
     */
    @Test
    void attestation条目不算架构() {
        ImageManifestChecker checker = checker(image -> AMD64_PLUS_ATTESTATION);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("arm64");
        // 判据按 os+architecture 拼串匹配：unknown/unknown 会作为"读到的平台"如实列出来，但它顶不掉任何一个 linux/*
        assertThat(ImageManifestChecker.architectures(AMD64_PLUS_ATTESTATION))
            .containsExactly("linux/amd64", "unknown/unknown");
    }

    /**
     * os 也是判据的一部分：要的是 linux/amd64，不是任何 amd64。
     * 这条断的是缺失项的原文（"缺 linux/amd64"），把前缀判据拆掉（只比 architecture）它才会红。
     */
    @Test
    void 非linux的amd64不算linux的amd64() {
        String windowsAmd64 = """
            {"schemaVersion":2,"manifests":[
              {"digest":"sha256:aaa","platform":{"os":"windows","architecture":"amd64"}},
              {"digest":"sha256:bbb","platform":{"os":"linux","architecture":"arm64"}}
            ]}""";
        ImageManifestChecker checker = checker(image -> windowsAmd64);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("缺 linux/amd64").contains("现有 windows/amd64");
    }

    @Test
    void 取不到index时放行但把未校验说清楚() {
        AtomicReference<String> logged = new AtomicReference<>("");
        ImageManifestChecker checker = new ImageManifestChecker(
            image -> {
                throw new java.io.UncheckedIOException(new java.io.IOException("registry unreachable"));
            },
            message -> logged.set(message));

        ImageManifestChecker.Result result = checker.check("palink-sandbox-dev:local");

        assertThat(result.allowed()).isTrue();
        assertThat(result.reason()).isEqualTo("UNVERIFIED");
        assertThat(logged.get()).contains("未能校验");
    }

    /**
     * "取不到"也包括"取回来的根本不是能解析的 index"：私有库 401 的 body、本机 build 出来的 tag 没人给读。
     * 这条钉的是 {@code check} 的契约——任何输入都不许把异常丢给调用方（Task 13 是起 Pod 之前调它），
     * 也钉住"解析"必须和"取"在同一条失败通道里。
     */
    @Test
    void index解析不了时也是未校验而不是抛() {
        AtomicReference<String> logged = new AtomicReference<>("");
        ImageManifestChecker checker = new ImageManifestChecker(
            image -> "not-a-json-document", message -> logged.set(message));

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isTrue();
        assertThat(result.reason()).isEqualTo("UNVERIFIED");
        assertThat(logged.get()).contains("未能校验");
    }

    /**
     * 反代的 HTML 错误页算"取不到"，不算"缺架构"：hutool 实测把它当 XML 解析成 {"html":{…}} 且<b>不抛</b>，
     * 少了这条守卫，一份 502 页面会被报成"缺 linux/amd64、linux/arm64"——把"看不见"当成"不存在"，
     * brief 判定表明令不许的那种误拒。
     */
    @Test
    void 读到HTML错误页时按未校验放行() {
        AtomicReference<String> logged = new AtomicReference<>("");
        ImageManifestChecker checker = new ImageManifestChecker(
            image -> "<html><body>502 Bad Gateway</body></html>", message -> logged.set(message));

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.reason()).isEqualTo("UNVERIFIED");
        assertThat(result.allowed()).isTrue();
        assertThat(logged.get()).contains("未能校验");
    }

    /**
     * 401 的 body 与"index 里一条 platform 都没有"同样是看不见，不是缺架构。
     * 这两个形态都要单独钉：前者是私有库的真实返回，后者是空 index——
     * 把它们和单架构 manifest 混成一档，或把单架构 manifest 的判据放宽到"没有 platform 就拒绝"，都会错。
     */
    @Test
    void 读到401的body与零条目index时按未校验放行() {
        String unauthorized = """
            {"errors":[{"code":"UNAUTHORIZED","message":"authentication required",
             "detail":[{"Path":"registry:repository/nexus3:pull"}]}]}""";
        String emptyIndex = """
            {"schemaVersion":2,"mediaType":"application/vnd.oci.image.index.v1+json","manifests":[]}""";

        for (String body : new String[] {unauthorized, emptyIndex}) {
            AtomicReference<String> logged = new AtomicReference<>("");
            ImageManifestChecker checker = new ImageManifestChecker(image -> body, message -> logged.set(message));

            ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

            assertThat(result.reason()).as("响应体 %s 应当走未校验", body).isEqualTo("UNVERIFIED");
            assertThat(result.allowed()).isTrue();
            assertThat(logged.get()).contains("未能校验");
        }
    }

    /**
     * Ruling 36：单架构镜像的 manifest 归<b>拒绝</b>档，不再是"看不见"。
     * 人手 `docker build && docker push` 的 tag 返回的就是这一份（无 manifests 数组、有 schemaVersion 与 config），
     * 它至多一个架构 —— "缺 amd64 还是缺 arm64"不可证，但"两个里必缺其一"可证，这正是本校验存在的理由。
     * 真实响应体没有把 architecture 写在 config 描述符里（实测），所以那句只能点名到 null，照样得拒绝。
     */
    @Test
    void 单架构manifest时拒绝并说清是单架构() {
        ImageManifestChecker checker = checker(image -> SINGLE_ARCH_MANIFEST);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).startsWith("ARCH_MISSING")
            .contains("linux/amd64、linux/arm64 必缺其一")
            .contains("config.architecture=null");
    }

    /**
     * 拒绝理由里能点名就要点名：config 里带着 os/architecture 的那一份要把 `linux/amd64` 之外的信息原样写出来，
     * 操作者不必再去解 digest。
     */
    @Test
    void 单架构manifest能点名架构时写进理由() {
        ImageManifestChecker checker = checker(image -> SINGLE_ARCH_MANIFEST_NAMING_ARCH);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("config.os=linux").contains("config.architecture=amd64");
    }

    /**
     * 契约不许被新分支破掉：config 在、但 architecture 缺失或<b>畸形</b>（不是对象）时，
     * {@code check} 仍不许把异常丢给调用方——一个只能按"看不见"处理，一个仍按"至多一个架构"拒绝，两条都不抛。
     */
    @Test
    void config残缺或畸形时不抛给调用方() {
        String configWithoutArchitecture = """
            {"schemaVersion":2,"config":{"digest":"sha256:ddd"},"layers":[]}""";
        String configIsNotAnObject = """
            {"schemaVersion":2,"config":"sha256:ddd","layers":[]}""";

        for (String body : new String[] {configWithoutArchitecture, configIsNotAnObject}) {
            AtomicReference<String> logged = new AtomicReference<>("");
            ImageManifestChecker checker = new ImageManifestChecker(image -> body, message -> logged.set(message));

            assertThatCode(() -> checker.check("example.com/ns/sbx:1"))
                .as("响应体 %s 不许把异常丢出去", body).doesNotThrowAnyException();
            ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

            // 落在哪一档都行（config 缺 architecture 的那份在拒绝档、config 不是对象的那份在看不见档），
            // 但都不许是"验过了"——读不出架构就放行成 OK，等于这道校验没做。
            assertThat(result.reason()).as("响应体 %s", body).isNotEqualTo("OK");
            if (result.allowed()) {
                // 放行只许是第三档，而且必须把"没校验"说出来
                assertThat(result.reason()).isEqualTo("UNVERIFIED");
                assertThat(logged.get()).contains("未能校验").contains("读到的不是 index");
            }
        }
    }

    /**
     * 两个都缺时那句要逐字稳定：Task 13 会把这句话原样落进 {@code stop_reason}，
     * 顺序来自 REQUIRED_ARCHES 而不是 Set.of 的迭代序（跨 JVM/版本会换），断言写死整串。
     */
    @Test
    void 两个架构都缺时按固定顺序报缺失() {
        String neitherRequired = """
            {"schemaVersion":2,"manifests":[
              {"digest":"sha256:aaa","platform":{"os":"linux","architecture":"arm"}},
              {"digest":"sha256:bbb","platform":{"os":"linux","architecture":"386"}}
            ]}""";
        ImageManifestChecker checker = checker(image -> neitherRequired);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.allowed()).isFalse();
        assertThat(result.reason()).contains("缺 linux/amd64、linux/arm64，现有 linux/arm、linux/386");
    }

    /**
     * 缺 os 或缺 architecture 的条目顶多算"有一个平台没说清"，不许拼成 `null/null` 混进"现有"列表：
     * 那句话是要给人看缺什么的，写成 `现有 linux/amd64、linux/null` 就没人敢信这份判据了。
     */
    @Test
    void 畸形platform条目不进现有列表() {
        String withMalformedEntries = """
            {"schemaVersion":2,"manifests":[
              {"digest":"sha256:aaa","platform":{"os":"linux","architecture":"amd64"}},
              {"digest":"sha256:bbb","platform":{"os":"linux"}},
              {"digest":"sha256:ccc","platform":{"architecture":"arm64"}},
              {"digest":"sha256:ddd"}
            ]}""";
        ImageManifestChecker checker = checker(image -> withMalformedEntries);

        ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

        assertThat(result.reason()).contains("缺 linux/arm64，现有 linux/amd64").doesNotContain("null");
        assertThat(ImageManifestChecker.architectures(withMalformedEntries)).containsExactly("linux/amd64");
    }

    @Test
    void 镜像引用不带tag时按latest判而不是报错() {
        // 断言写在 fetcher lambda 里能生效，靠的是 check 只 catch RuntimeException：
        // AssertionError 是 Error，会原样穿过 catch 抛出。别把 catch 放宽到 Throwable——那等于把这条测试拆掉。
        ImageManifestChecker checker = checker(image -> {
            assertThat(image).contains(":");
            return TWO_ARCH;
        });

        assertThat(checker.check("example.com/ns/sbx").allowed()).isTrue();
    }

    /**
     * brief 的 Files 段点了 registry/ 下两份 fixture：它们既要当文档也要真的被读，
     * 否则"文件里写的架构与代码判出来的不是一回事"这种漂移没人拦。
     */
    @Test
    void classpath里的fixture与内联常量同判() {
        String twoArch = fixture("index-two-arch.json");
        String amd64Only = fixture("index-amd64-only.json");

        assertThat(checker(image -> twoArch).check("example.com/ns/sbx:1").allowed()).isTrue();

        ImageManifestChecker.Result refused = checker(image -> amd64Only).check("example.com/ns/sbx:1");
        assertThat(refused.allowed()).isFalse();
        assertThat(refused.reason()).contains("arm64");
    }

    /**
     * ACCEPT 里必须四种类型都在（index、manifest list，以及两种单 manifest）：
     * 只声明前两种时，严格遵循内容协商的 registry 会对单架构镜像直接回 406，
     * 而 406 是非 200 → UNVERIFIED——Ruling 36 那一档在真实链路上就永远走不到。
     * 常量是私有的、真实取法要出网，所以这里反射读字段钉字面值，不起容器也不碰网络。
     */
    @Test
    void 协商头带上单manifest类型免得406() throws Exception {
        var field = ImageManifestChecker.class.getDeclaredField("ACCEPT");
        field.setAccessible(true);

        assertThat((String) field.get(null)).contains(
            "application/vnd.oci.image.index.v1+json",
            "application/vnd.docker.distribution.manifest.list.v2+json",
            "application/vnd.oci.image.manifest.v1+json",
            "application/vnd.docker.distribution.manifest.v2+json");
    }

    private static String fixture(String name) {
        try (var in = ImageManifestCheckerTest.class.getResourceAsStream("/registry/" + name)) {
            assertThat(in).as("fixture %s 要在 test classpath 的 /registry/ 下", name).isNotNull();
            return new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        catch (java.io.IOException ex) {
            throw new AssertionError("读 fixture " + name + " 失败", ex);
        }
    }

    private static ImageManifestChecker checker(java.util.function.Function<String, String> fetch) {
        return new ImageManifestChecker(fetch, message -> {
        });
    }
}
