package com.virtheart.palink.core.sandbox;

import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 架构校验的三档结果都要单独钉，尤其是"读不到就放行"这一档——
 * 它最容易被顺手写成"读不到就拒绝"，那样本机（读不到目标 registry 的 index：没网、私有库、
 * 本地 build 出来的 tag，实测连匿名打 Docker Hub 都是 401）就永远起不了沙盒；
 * 也最容易被写成"读不到就当成有"，那等于没有这道校验。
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
     * 读到的根本不是 index 时同样算"取不到"，不算"缺架构"。两个形态都要钉住：
     * 反代的 HTML 错误页（hutool 实测把它当 XML 解析成 {"html":{…}} 且<b>不抛</b>，
     * 少了这条守卫，一份 502 页面会被报成"缺 linux/amd64、linux/arm64"），
     * 和单架构镜像的 manifest（它压根没有 manifests 数组，我们拿不到任何 platform 证据）。
     */
    @Test
    void 读到的不是index时按未校验放行() {
        String singleArchManifest = """
            {"schemaVersion":2,"mediaType":"application/vnd.docker.distribution.manifest.v2+json",
             "config":{"mediaType":"application/vnd.docker.container.image.v1+json","digest":"sha256:ddd"},
             "layers":[{"digest":"sha256:eee"}]}""";

        for (String body : new String[] {"<html><body>502 Bad Gateway</body></html>", singleArchManifest}) {
            AtomicReference<String> logged = new AtomicReference<>("");
            ImageManifestChecker checker = new ImageManifestChecker(image -> body, message -> logged.set(message));

            ImageManifestChecker.Result result = checker.check("example.com/ns/sbx:1");

            assertThat(result.reason()).as("响应体 %s 应当走未校验", body).isEqualTo("UNVERIFIED");
            assertThat(result.allowed()).isTrue();
            assertThat(logged.get()).contains("未能校验");
        }
    }

    @Test
    void 镜像引用不带tag时按latest判而不是报错() {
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
