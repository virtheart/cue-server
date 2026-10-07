package com.virtheart.palink.core.model;

import cn.hutool.core.util.StrUtil;
import com.virtheart.palink.entity.ModelConfig;
import io.agentscope.core.model.CachePolicy;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ModelCreationContext;
import io.agentscope.core.model.ModelRegistry;
import org.springframework.stereotype.Component;

import java.util.Map;

/**
 * 把 cue_model_config 的一行变成可调用的 AgentScope Model。
 *
 * <p>{@code provider} 存的是厂商，不是 SDK 的分派键——同一个百炼账号既能走兼容模式也能走原生路径，
 * 所以协议只看 {@code api_style}。兼容模式的 base_url 填到版本段为止，框架自己在后面接 /chat/completions；
 * 实测同一把 key 打原生 services/aigc 路径会返回 400 "url error"。
 *
 * <p>每次都新建实例（cachePolicy = DISABLED）：换密钥或改地址立刻生效，底层 HTTP 连接池仍是共享单例，
 * 建一个 Model 对象的成本可以忽略。
 */
@Component
public class ModelFactory {

    /** api_style → ModelRegistry 的协议前缀。前缀来自各扩展用 ServiceLoader 注册的 name()。 */
    private static final Map<String, String> PROTOCOLS = Map.of(
        "OPENAI_COMPAT", "openai",
        "DASHSCOPE_NATIVE", "dashscope");

    /**
     * 按配置行构造 Model。
     *
     * @param callable 候选行与它的密钥
     * @return AgentScope 的 Model，直接调 stream 即可
     * @throws IllegalStateException 密钥为空或协议不认识——这两种都是配置错误，不是运行时抖动
     */
    public Model create(ModelCatalog.Callable callable) {
        ModelConfig row = callable.config();
        if (StrUtil.isBlank(callable.apiKey())) {
            throw new IllegalStateException("型号 " + row.getModelCode() + " 的密钥是空的");
        }
        String protocol = PROTOCOLS.get(row.getApiStyle());
        if (protocol == null) {
            throw new IllegalStateException("型号 " + row.getModelCode() + " 的 api_style 不受支持：" + row.getApiStyle());
        }
        ModelCreationContext context = ModelCreationContext.builder()
            .apiKey(callable.apiKey())
            .baseUrl(blankToNull(row.getBaseUrl()))
            .stream(row.getStream() != null && row.getStream() == 1)
            .cachePolicy(CachePolicy.DISABLED)
            .build();
        return ModelRegistry.resolve(protocol + ":" + row.getModelCode(), context);
    }

    /**
     * 列里用空串表示"沿用厂商默认地址"（空串是为了让它能进唯一索引与默认值），传给框架前要还原成 null。
     */
    private String blankToNull(String value) {
        return StrUtil.isBlank(value) ? null : value;
    }
}
