package io.github.iweidujiang.springinsight.server.settings;

import lombok.Data;

/**
 * 链路列表里保存的一组常用筛选。
 *
 * @author 苏渡苇
 * @since 2026-12-25
 */
@Data
public class TraceSavedFilter {

    /** 稳定 ID，删除和恢复时用 */
    private String id = "";
    /** 给人看的名称 */
    private String name = "";
    /** 服务名；空表示全部 */
    private String service = "";
    /** all / error / ok */
    private String status = "all";
    /** 最慢起，毫秒；0 表示不限 */
    private int minDurationMs;
    /** 路径前缀；空表示不限 */
    private String pathPrefix = "";
}
