package com.ai.agentlearning.agent.sub;

import java.util.List;

/**
 * 领域向委派层声明的只读查询契约。description 给主模型选择接收方，prompt 只给本领域模型。
 * 列表和详情工具名只用于装配白名单，平台不会用这些字符串匹配用户原话。
 */
public record Domain(String name, String description, String prompt, String listTool, String detailTool,
                     String argument, String idField, String statusField, List<String> fields, String followUp) {}
