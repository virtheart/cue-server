package com.virtheart.palink.core.agent;

import io.agentscope.core.tool.Tool;

import java.lang.reflect.Method;

/** 测试辅助：读 @Tool 的名字。防"权限表写的是一个名、注册上去是另一个名"这种静默错位。 */
final class ToolsMeta {

    private ToolsMeta() {
    }

    static String nameOf(Class<?> owner, String methodName) {
        for (Method method : owner.getDeclaredMethods()) {
            if (method.getName().equals(methodName)) {
                Tool tool = method.getAnnotation(Tool.class);
                if (tool == null) {
                    throw new IllegalStateException(methodName + " 上没有 @Tool");
                }
                return tool.name();
            }
        }
        throw new IllegalStateException(owner.getSimpleName() + " 里没有方法 " + methodName);
    }
}
