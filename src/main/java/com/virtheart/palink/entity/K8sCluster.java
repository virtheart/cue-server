package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.FieldStrategy;
import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * K8s 集群，对应表 cue_k8s_cluster。
 *
 * <p>{@link #connCode} 才是对外身份：沙盒行与调度日志都引用它而不是自增 id——
 * 换库、迁移时 id 会变，业务码不会。
 *
 * <p>{@link #apiServerUrl} 不接受入参，由服务端解析 kubeconfig 派生（见 {@code KubeConfigView}）。
 */
@Data
@TableName("cue_k8s_cluster")
public class K8sCluster {

    /** 自增主键，只在库内使用。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 业务码，创建后不可改。 */
    private String connCode;

    /**
     * 活行标记，数据库生成列，只读。
     *
     * <p>{@code uk_conn_code_active} 建在 (conn_code, conn_active_flag) 上：
     * 未删的行同码只能有一条，逻辑删除后同一码可以再登记回来。
     * 三种 NEVER 策略是必需而不是保险：这一列由 deleted 推导，写它 MySQL 直接拒。
     */
    @TableField(value = "conn_active_flag", insertStrategy = FieldStrategy.NEVER,
        updateStrategy = FieldStrategy.NEVER, whereStrategy = FieldStrategy.NEVER)
    @JsonIgnore
    private Integer connActiveFlag;

    /** 展示名。 */
    private String displayName;

    /** 厂商标识，仅展示与路由辅助。 */
    private String vendor;

    /** 地域，仅调度辅助。 */
    private String region;

    /** API Server 地址，从 kubeconfig 派生。 */
    private String apiServerUrl;

    /** 默认命名空间，空串表示用 {@code palink.sandbox.namespace}。 */
    private String defaultNamespace;

    /** 允许用途，逗号分隔；含 {@code AGENT_SANDBOX} 才进沙箱池。 */
    private String allowedUses;

    /**
     * kubeconfig 的密文。
     *
     * <p>与 {@code ApiCredential.apiKey} 同一条规矩：只许写不许读——任何把本实体直接序列化给前端的
     * 接口都带不出它（WRITE_ONLY），管理端要展示只能给脱敏摘要。
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String kubeconfigCipher;

    /** 建连超时毫秒。 */
    private Integer connectTimeoutMs;

    /** 单请求超时毫秒。 */
    private Integer requestTimeoutMs;

    /** 兜底声明容量（毫核），只在读不到节点容量时用。 */
    private Long capacityCpuMillis;

    /** 兜底声明容量（MB）。 */
    private Long capacityMemoryMb;

    /** 调度升序：先试小值。 */
    private Integer priority;

    /** 状态：ACTIVE 在用、DISABLED 停用。 */
    private String status;

    /** 连通验证状态：UNKNOWN/PASSED/FAILED。只有 PASSED 进候选。 */
    private String verifyStatus;

    /** 验证时读到的版本串。 */
    private String clusterVersion;

    /** 最近一次验证时刻。 */
    private LocalDateTime verifiedAt;

    /** 最近一次失败原因，空串表示没有失败过。 */
    private String lastError;

    /** 创建时间，MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /**
     * 更新时间，MySQL 的 ON UPDATE 维护。
     *
     * <p>它同时是客户端缓存键里的"配置版本"：改一行（换凭据、改超时）这一列必然变，
     * 旧客户端就自动失效。不为这个再单独建一列版本号——两份真相。
     */
    private LocalDateTime updateTime;

    /** 逻辑删除标记。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
