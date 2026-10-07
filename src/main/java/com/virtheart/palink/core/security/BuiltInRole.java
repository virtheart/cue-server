package com.virtheart.palink.core.security;

import lombok.Getter;

/**
 * 内置角色清单：代码、中文名与用途说明的唯一来源。
 *
 * <p>系统初始化按它种角色、注册按它授予 user、角色管理按它拒绝删除或重名——
 * 这三处只要各写一份字面量，就会出现"改了种子清单但校验还认旧的"这类不一致。
 */
@Getter
public enum BuiltInRole {

    /** 平台管理接口的准入角色 */
    ADMIN(BuiltInRole.ADMIN_CODE, "超级管理员", "可访问用户管理与后续平台管理接口"),

    /** PA联界、CloudPC、资料库的归属主体；注册即授予 */
    USER(BuiltInRole.USER_CODE, "普通用户", "PA联界、CloudPC、资料库的归属主体");

    /**
     * 可访问用户管理与后续平台管理接口。
     *
     * <p>{@code @SaCheckRole} 的注解值必须是编译期常量，拿不到 {@code ADMIN.getCode()}，
     * 所以角色码以常量形式留在这里，让控制器注解和枚举共用同一份字面量。
     */
    public static final String ADMIN_CODE = "admin";

    /** 注册即授予的角色码 */
    public static final String USER_CODE = "user";

    /** 落库与 Sa-Token 校验使用的标识 */
    private final String code;

    /** 界面展示的中文名 */
    private final String name;

    /** 建表后首次初始化时写进 remark 的说明 */
    private final String remark;

    BuiltInRole(String code, String name, String remark) {
        this.code = code;
        this.name = name;
        this.remark = remark;
    }

    /**
     * 判断一个角色标识是否属于内置角色。
     *
     * @param code 待判别的角色标识，允许为 null
     */
    public static boolean isBuiltIn(String code) {
        for (BuiltInRole role : values()) {
            if (role.code.equals(code)) {
                return true;
            }
        }
        return false;
    }
}
