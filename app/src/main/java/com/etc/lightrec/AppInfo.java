package com.etc.lightrec;

/** 应用级常量：作者、版本、开源仓库。 */
public final class AppInfo {

    public static final String APP_NAME = "轻录";
    public static final String AUTHOR = "etc";
    public static final String VERSION_NAME = "1.0.3";
    public static final int VERSION_CODE = 4;

    /** GitHub 仓库（所有者/仓库名），自动更新从这里读取 Release。 */
    public static final String GITHUB_REPO = "ETQWFD/lightrec";

    private AppInfo() {
    }

    public static String latestReleaseApi() {
        return "https://api.github.com/repos/" + GITHUB_REPO + "/releases/latest";
    }

    public static String repoUrl() {
        return "https://github.com/" + GITHUB_REPO;
    }
}
