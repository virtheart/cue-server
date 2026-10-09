package com.virtheart.palink.core.file;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

/**
 * 单测替身：写请求记进内存，读链接拼成可断言的固定形状，不碰网络也不起 Spring。
 *
 * <p>签出来的地址刻意带上 ttl（{@code ?e=秒数}），这样"哪一档有效期用在哪条路上"是能被测试钉住的，
 * 而不是只在配置里写着一个没人验证的数字。
 */
public class StubObjectStore implements ObjectStore {

    /** 一次写入的快照。 */
    public record Written(String key, byte[] bytes, String contentType) {
    }

    private final String base;

    private final List<Written> writes = new ArrayList<>();

    public StubObjectStore() {
        this("https://oss.example.com/cue/");
    }

    public StubObjectStore(String base) {
        this.base = base;
    }

    @Override
    public void put(String key, byte[] bytes, String contentType) {
        writes.add(new Written(key, bytes, contentType));
    }

    @Override
    public String accessUrl(String key, Duration ttl, Rendition rendition) {
        String fop = rendition.fop() == null ? "" : "?" + rendition.fop();
        return base + key + fop + "&e=" + ttl.toSeconds();
    }

    /** 已经写过的对象，按调用顺序。 */
    public List<Written> writes() {
        return writes;
    }

    /** 最后一次写入；一次都没写时返回 null。 */
    public Written lastWrite() {
        return writes.isEmpty() ? null : writes.get(writes.size() - 1);
    }
}
