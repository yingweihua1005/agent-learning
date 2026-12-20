package com.ai.agentlearning.agent.sub;

import java.util.List;

/**
 * 领域向委派层声明的只读查询契约。description 给主模型选择接收方，prompt 只给本领域模型。
 * 这里只定义领域返回的业务字段和追问方式。工具由所选 MCP 服务发现，具体调用由子模型决定。
 */
public record Domain(String name, String description, String prompt,
                     String idField, String statusField, List<String> fields, String followUp) {}
