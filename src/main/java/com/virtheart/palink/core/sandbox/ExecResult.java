package com.virtheart.palink.core.sandbox;

/**
 * 一次执行的结果。
 *
 * @param exitCode  容器里命令的退出码；超时由 agent 侧报 124
 * @param stdout    标准输出，已按上限截断
 * @param stderr    标准错误，已按上限截断
 * @param truncated 是否发生过截断（任一路）
 */
public record ExecResult(int exitCode, String stdout, String stderr, boolean truncated) {
}
