package io.github.iweidujiang.springinsight.server.security;

import lombok.Data;

/**
 * 设置页提交的安全项。口令和密码留空表示不修改；服务端只把校验值写入数据目录。
 *
 * @author 苏渡苇
 * @since 2026-12-15
 */
@Data
public class ConsoleSecuritySaveRequest {
    private boolean ingestRequired;
    private String ingestToken = "";
    private boolean uiAuthEnabled;
    private String uiUsername = "";
    private String uiPassword = "";
    private boolean viewerEnabled;
    private String viewerUsername = "";
    private String viewerPassword = "";
}
