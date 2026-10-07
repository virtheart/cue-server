package com.virtheart.palink.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 供应商密钥，对应表 cue_api_credential。
 *
 * <p>密钥单独成表而不是抄在每行型号配置里：百炼一个账号一把 key 覆盖多个型号，
 * vhsys 那边同一把 116 字符的密钥在表里被复制了三遍，换 key 就得改多行、漏一行就一半新一半旧。
 */
@Data
@TableName("cue_api_credential")
public class ApiCredential {

    /** 密钥 ID，数据库自增。 */
    @TableId(type = IdType.AUTO)
    private Long id;

    /** 厂商标识，小写归一，如 bailian。 */
    private String provider;

    /** 别名，如 bailian-dev；型号配置按别名引用，密钥串本身不在多处出现。 */
    private String name;

    /**
     * 密钥值。
     *
     * <p>只许写不许读：任何把本实体直接序列化给前端的接口都不会带出它，管理端要展示只能给脱敏摘要。
     * 开发期明文入库（与 .env 同安全级），上线前换成 hutool 密文并配 CUE_SECRET_KEY。
     */
    @JsonProperty(access = JsonProperty.Access.WRITE_ONLY)
    private String apiKey;

    /** 状态：ACTIVE 可用、DISABLED 停用。停用后引用它的型号在调度时被跳过。 */
    private String status;

    /** 备注，写清这把 key 属于哪个百炼账号或资源包。 */
    private String remark;

    /** 创建时间，由 MySQL 默认值维护。 */
    private LocalDateTime createTime;

    /** 更新时间，由 MySQL 的 ON UPDATE 自动维护。 */
    private LocalDateTime updateTime;

    /** 逻辑删除标记：0 正常，1 已删除。查询自动追加 deleted = 0。 */
    @TableLogic
    @JsonIgnore
    private Integer deleted;
}
