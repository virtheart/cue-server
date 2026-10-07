package com.virtheart.palink.core.model;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.virtheart.palink.entity.ApiCredential;
import com.virtheart.palink.entity.ModelConfig;
import com.virtheart.palink.mapper.ApiCredentialMapper;
import com.virtheart.palink.mapper.ModelConfigMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Semaphore;
import java.util.stream.Collectors;

/**
 * 型号候选集与它的运行态：谁能被选、还剩几个并发位、连续失败要不要冷却。
 *
 * <p>每次调用都现取一次候选集（两条 select，行数都是个位到几十），不做缓存：改 status、priority
 * 或换密钥立刻生效，也就没有"缓存什么时候失效"这一层逻辑要维护。
 *
 * <p>并发位是进程内信号量——单实例下它就是准确值。真要多实例跑，那天要换成跨节点租约；
 * 现在预置那套只会让"这次为什么没选我"更难查。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ModelCatalog {

    /** 可调度。 */
    public static final String STATUS_ACTIVE = "ACTIVE";

    /** 人工禁用，调度跳过。 */
    public static final String STATUS_DISABLED = "DISABLED";

    /** 连续失败冷却，到期自动放回候选。 */
    public static final String STATUS_COOLDOWN = "COOLDOWN";

    /** 上游账号额度耗尽，到期自动放回候选；恢复时间与冷却共用一个旋钮，人工置回 ACTIVE 也行。 */
    public static final String STATUS_QUOTA_EXHAUSTED = "QUOTA_EXHAUSTED";

    private final ModelConfigMapper modelConfigMapper;

    private final ApiCredentialMapper credentialMapper;

    /** 连续失败计数：只在进程内，重启即清零——冷却本身已经写进库了，不必再持久化计数。 */
    private final Map<Long, Integer> consecutiveFailures = new ConcurrentHashMap<>();

    private final Map<Long, Slot> slots = new ConcurrentHashMap<>();

    @Value("${palink.model.failure-threshold:3}")
    private int failureThreshold;

    @Value("${palink.model.cooldown-seconds:300}")
    private int cooldownSeconds;

    /**
     * 一行型号配置 + 它实际能用的密钥。
     *
     * <p>密钥跟着行走而不是让调用方再查一次：候选集组装时已经把手上的密钥表读完了。
     */
    public record Callable(ModelConfig config, String apiKey) {
    }

    /**
     * 一个型号的并发槽位。带上容量是为了在配置改动时判断要不要重建信号量。
     */
    public record Slot(Semaphore semaphore, int capacity) {
    }

    /**
     * 取当前可调度候选集，按 priority 升序、同优先级按 id 升序。
     *
     * <p>COOLDOWN 与 QUOTA_EXHAUSTED 只要 cooldown_until 已过就一并放回，不需要谁来"解锁"。
     * 密钥被停用的行不会出现在结果里：型号本身没问题，是那把 key 不能用。
     */
    public List<Callable> candidates() {
        LocalDateTime now = LocalDateTime.now();
        List<ModelConfig> rows = modelConfigMapper.selectList(Wrappers.<ModelConfig>lambdaQuery()
            .and(w -> w.eq(ModelConfig::getStatus, STATUS_ACTIVE)
                .or(x -> x.in(ModelConfig::getStatus, STATUS_COOLDOWN, STATUS_QUOTA_EXHAUSTED)
                    .le(ModelConfig::getCooldownUntil, now)))
            .orderByAsc(ModelConfig::getPriority)
            .orderByAsc(ModelConfig::getId));
        if (rows.isEmpty()) {
            return List.of();
        }
        Map<Long, String> keys = credentialMapper.selectList(Wrappers.<ApiCredential>lambdaQuery()
            .eq(ApiCredential::getStatus, STATUS_ACTIVE))
            .stream()
            .collect(Collectors.toMap(ApiCredential::getId, ApiCredential::getApiKey, (a, b) -> a));
        return rows.stream()
            .filter(row -> keys.containsKey(row.getCredentialId()))
            .map(row -> new Callable(row, keys.get(row.getCredentialId())))
            .toList();
    }

    /**
     * 占用一个并发位。
     *
     * @return 拿到的槽位；满了返回 null，调用方应当往下一个候选走
     */
    public Slot occupy(ModelConfig row) {
        Slot slot = slots.compute(row.getId(), (id, old) ->
            old != null && old.capacity() == row.getMaxConcurrency()
                ? old
                : new Slot(new Semaphore(row.getMaxConcurrency(), true), row.getMaxConcurrency()));
        return slot.semaphore().tryAcquire() ? slot : null;
    }

    /**
     * 归还占用位。必须还给 {@link #occupy} 拿到的那个对象——配置改过容量时，
     * 按 id 现查会还到新的信号量上，凭空多出一个位。
     */
    public void release(Slot slot) {
        slot.semaphore().release();
    }

    /**
     * 一次成功调用清零该型号的连续失败计数。
     */
    public void recordSuccess(Long modelConfigId) {
        consecutiveFailures.remove(modelConfigId);
    }

    /**
     * 记一次失败。
     *
     * @return 是否因此进入冷却；没到阈值返回 false
     */
    public boolean recordFailure(ModelConfig row) {
        int hits = consecutiveFailures.merge(row.getId(), 1, Integer::sum);
        if (hits < failureThreshold) {
            return false;
        }
        consecutiveFailures.remove(row.getId());
        writeStatus(row.getId(), STATUS_COOLDOWN, LocalDateTime.now().plusSeconds(cooldownSeconds));
        log.warn("型号 {} 连续失败 {} 次，冷却 {} 秒", row.getModelCode(), hits, cooldownSeconds);
        return true;
    }

    /**
     * 置为上游额度耗尽：这不是换型号能解决的问题，但同账号的其它型号也大概率调不通，
     * 所以整行退出候选，到期再放回来。
     */
    public void markQuotaExhausted(ModelConfig row, LocalDateTime until) {
        writeStatus(row.getId(), STATUS_QUOTA_EXHAUSTED, until);
        log.warn("型号 {} 判定为上游额度耗尽，退出候选到 {}", row.getModelCode(), until);
    }

    public int cooldownSeconds() {
        return cooldownSeconds;
    }

    /**
     * 只动 status 与 cooldown_until 两列：其余字段是并发写过的，重写会覆盖。
     */
    private void writeStatus(Long id, String status, LocalDateTime until) {
        modelConfigMapper.update(null, Wrappers.<ModelConfig>lambdaUpdate()
            .set(ModelConfig::getStatus, status)
            .set(ModelConfig::getCooldownUntil, until)
            .eq(ModelConfig::getId, id));
    }
}
