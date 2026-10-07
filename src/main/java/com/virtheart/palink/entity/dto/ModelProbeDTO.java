package com.virtheart.palink.entity.dto;

import io.swagger.v3.oas.annotations.media.Schema;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import lombok.Data;

/**
 * 模型探测入参：只有要发出去的那句话。
 *
 * <p>不接 modelCode——探测要验的正是"调度自己会选谁"，指定型号就绕过 status、priority 与并发位了。
 */
@Data
@Schema(description = "模型探测入参")
public class ModelProbeDTO {

    @NotBlank(message = "请输入要发送的内容")
    @Size(max = 2000, message = "内容长度不能超过 2000 字")
    @Schema(description = "发给模型的一句话", requiredMode = Schema.RequiredMode.REQUIRED)
    private String prompt;
}
