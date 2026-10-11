package com.virtheart.palink.core.model;

import io.agentscope.core.message.Msg;
import io.agentscope.core.model.ChatResponse;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
import io.agentscope.core.model.ToolSchema;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/**
 * 脚本化的假模型：每次被调用时按"这是本模型第几次被调用"回一份预先写好的回复，一个字节都不出网。
 *
 * <p>它是从 {@code AgentReplyServiceTest} 的私有内部类 {@code ScriptedModel} 整体搬出来的（Task 11 Step 0），
 * 搬的唯一理由是<b>搬家不改断言</b>：内部类是私有的，门控端到端类
 * （{@code PersonaConfirmLiveTest}）拿到的是 {@code @Autowired} 的真 {@code AgentReplyService}，
 * 换不上 runner 内部的那个类，只能靠 Spring 的 bean 覆盖往 {@code ModelFactory} 上装一个假模型。
 * 而恢复那一轮<b>一定会再调一次模型</b>（工具跑完要出那句定稿），不接假模型就会真打百炼 ——
 * 门控测试不该花钱，也不该看网络脸色。
 *
 * <p>脚本按调用序号给（{@link Function} 的入参从 1 开始），而不是内部写死"第一轮干什么、第二轮干什么"：
 * 挂起、同意、拒绝、过期四条流程要的脚本各不相同，写死的版本每加一条流程就要多一个内部类。
 * 序号而不是"上一次回了什么"作入参，是因为调用方手里有整条流程，它才知道第 2 次该回正文。
 *
 * <p>{@link #rounds} 记下每次被调用时看到的上下文，用例据此断言框架递给模型的东西
 * （人设出现一次、工具结果带回来、历史没被重复喂）——那是本仓唯一能看见框架内部输入的窗口，
 * 换成真模型就只能靠花钱去猜。
 *
 * <p>{@link #calls} 记的是<b>模型被问了几次</b>：挂起的那一轮答案必须是 1 次
 * （框架在工具执行之前就停了，再去问第二次就是替用户点头），所以这个计数是被断言的，不是日志。
 */
public final class ScriptedModels implements Model {

    /** 每次被调用时回什么：入参是第几次调用（从 1 开始）。 */
    private final Function<Integer, ChatResponse> script;

    /** {@link #getModelName()} 要回的东西；两条流程要的型号名不同，交给构造。 */
    private final String modelName;

    /**
     * 每次调用看到的上下文快照。
     *
     * <p>存快照而不是原引用：框架在两次调用之间会往上下文里追加工具结果，留着原引用的话
     * {@code rounds.get(0)} 读到的是<b>断言那一刻</b>的上下文，"第二次调用才看见工具结果"这句就永远验不上。
     */
    public final List<List<Msg>> rounds = new ArrayList<>();

    /** 被调用了几次。公有是为了让用例直接读（{@code calls.get()}），与搬过来之前在内部类里的写法一致。 */
    public final AtomicInteger calls = new AtomicInteger();

    /**
     * @param script 每次调用该回什么，入参是第几次调用（从 1 开始）
     */
    public ScriptedModels(Function<Integer, ChatResponse> script) {
        this("scripted", script);
    }

    /**
     * @param modelName 型号名，只用于框架侧的记账与日志
     * @param script    每次调用该回什么，入参是第几次调用（从 1 开始）
     */
    public ScriptedModels(String modelName, Function<Integer, ChatResponse> script) {
        this.modelName = modelName;
        this.script = script;
    }

    @Override
    public Flux<ChatResponse> stream(List<Msg> messages, List<ToolSchema> tools, GenerateOptions options) {
        rounds.add(List.copyOf(messages));
        return Flux.just(script.apply(calls.incrementAndGet()));
    }

    @Override
    public String getModelName() {
        return modelName;
    }
}
