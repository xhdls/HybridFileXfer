#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <windows.h>
#include <urlmon.h>
#include <ctype.h>
#include <conio.h>

#pragma comment(lib, "urlmon.lib")

#pragma execution_character_set("utf-8")

// 验证 IP 地址是否合法
int is_valid_ip(const char *ip_addr) {
    int num, dots = 0;
    const char *ptr = ip_addr;

    if (ip_addr == NULL) return 0;

    while (*ptr) {
        if (*ptr == '.') {
            dots++;
        } else if (!isdigit((unsigned char)*ptr)) {
            return 0;
        }
        ptr++;
    }

    if (dots != 3) return 0;

    char temp[256];
    strncpy(temp, ip_addr, sizeof(temp) - 1);
    temp[sizeof(temp) - 1] = 0;
    char *token = strtok(temp, ".");

    while (token) {
        num = atoi(token);
        if (num < 0 || num > 255) {
            return 0;
        }
        token = strtok(NULL, ".");
    }

    return 1;
}

// 去除字符串末尾的换行符和回车符
void strip_newline(char *s) {
    size_t len = strlen(s);
    while (len > 0 && (s[len - 1] == '\n' || s[len - 1] == '\r')) {
        s[--len] = 0;
    }
}

// 去除字符串首尾的空格和制表符
char *trim_spaces(char *s) {
    char *end;
    while (*s == ' ' || *s == '\t') s++;
    end = s + strlen(s);
    while (end > s && (end[-1] == ' ' || end[-1] == '\t')) {
        *--end = 0;
    }
    return s;
}

// 判断输入是否为退出指令
int is_exit_command(const char *s) {
    return _stricmp(s, "exit") == 0 || _stricmp(s, "quit") == 0 || _stricmp(s, "q") == 0;
}

// 获取 exe 所在目录，以反斜杠结尾
void get_exe_dir(char *buf, size_t size) {
    GetModuleFileName(NULL, buf, (DWORD)size);
    char *slash = strrchr(buf, '\\');
    if (slash != NULL) {
        slash[1] = 0;
    }
}

// 读取记忆的设置：无线 IP 与有线设备 ID
void read_config(const char *exe_dir, char *wireless_ip, size_t ip_size, char *device_id, size_t dev_size) {
    wireless_ip[0] = 0;
    device_id[0] = 0;

    char path[1024];
    snprintf(path, sizeof(path), "%shybridfilexfer_device.ini", exe_dir);

    FILE *f = fopen(path, "r");
    if (f == NULL) {
        return;
    }

    char line[512];
    while (fgets(line, sizeof(line), f) != NULL) {
        strip_newline(line);
        if (strncmp(line, "wireless_ip=", 12) == 0) {
            strncpy(wireless_ip, line + 12, ip_size - 1);
            wireless_ip[ip_size - 1] = 0;
        } else if (strncmp(line, "device_id=", 10) == 0) {
            strncpy(device_id, line + 10, dev_size - 1);
            device_id[dev_size - 1] = 0;
        }
    }
    fclose(f);
}

// 写入记忆的设置
void write_config(const char *exe_dir, const char *wireless_ip, const char *device_id) {
    char path[1024];
    snprintf(path, sizeof(path), "%shybridfilexfer_device.ini", exe_dir);

    FILE *f = fopen(path, "w");
    if (f == NULL) {
        return;
    }
    fprintf(f, "wireless_ip=%s\n", wireless_ip == NULL ? "" : wireless_ip);
    fprintf(f, "device_id=%s\n", device_id == NULL ? "" : device_id);
    fclose(f);
}

// 丢弃控制台中尚未读取的残留按键，避免程序结束后残留输入误触发选项
void flush_pending_keys(void) {
    while (_kbhit()) {
        _getch();
    }
}

// 读取一行输入（自动去除换行与首尾空白，并清理残留按键）。
// 返回 1 = 正常读到内容；0 = 输入了 exit，程序退出；-1 = 输入已结束
int read_line(char *buf, size_t size) {
    fflush(stdout);
    flush_pending_keys();
    if (fgets(buf, (int)size, stdin) == NULL) {
        printf("\n输入已结束，自动退出。\n");
        return -1;
    }
    strip_newline(buf);
    char *text = trim_spaces(buf);
    if (text != buf) {
        memmove(buf, text, strlen(text) + 1);
    }
    if (is_exit_command(buf)) {
        printf("已退出 HybridFileXfer。\n");
        return 0;
    }
    return 1;
}

int main() {
    SetConsoleOutputCP(CP_UTF8);
    SetConsoleCP(CP_UTF8);

    char jdk_directory[] = "dragonwell-21.0.5.0.5+9-GA";
    char jdk_zip_file[] = "dragonwell_jdk.zip";
    char jdk_url[] = "https://dragonwell.oss-cn-shanghai.aliyuncs.com/21.0.5.0.5%2B9/Alibaba_Dragonwell_Extended_21.0.5.0.5.9_x64_windows.zip";
    char temp_directory[] = "temp_jdk_extract";

    int use_system_java = 0;

    printf("正在检查系统Java环境...\n");
    if (system("java -version > nul 2>&1") == 0) {
        use_system_java = 1;
        printf("检测到系统Java，将使用系统Java执行。\n");
    } else {
        printf("未检测到系统Java，正在检查内置JDK...\n");

        if (GetFileAttributes(jdk_directory) == INVALID_FILE_ATTRIBUTES) {
            printf("JDK 文件不存在，正在下载...\n");
            HRESULT hr = URLDownloadToFile(NULL, jdk_url, jdk_zip_file, 0, NULL);
            if (SUCCEEDED(hr)) {
                printf("JDK 文件下载完成：%s\n", jdk_zip_file);

                printf("正在解压 JDK 文件...\n");
                char unzip_command[512];
                snprintf(unzip_command, sizeof(unzip_command), "powershell -Command \"Expand-Archive -Path %s -DestinationPath %s\"", jdk_zip_file, temp_directory);
                int result = system(unzip_command);

                if (result == 0) {
                    printf("JDK 文件解压缩完成。\n");

                    printf("正在移动 JDK 文件到正确位置...\n");
                    snprintf(unzip_command, sizeof(unzip_command), "move %s\\dragonwell-21.0.5.0.5+9-GA %s", temp_directory, jdk_directory);
                    result = system(unzip_command);

                    if (result != 0) {
                        printf("移动 JDK 文件失败，请检查系统权限和文件结构。\n");
                    }

                    snprintf(unzip_command, sizeof(unzip_command), "rmdir /s /q %s", temp_directory);
                    result = system(unzip_command);
                    if (result != 0) {
                        printf("删除临时目录失败，请手动清理目录：%s\n", temp_directory);
                    }

                    remove(jdk_zip_file);
                } else {
                    printf("解压缩失败，请检查系统是否安装了 PowerShell 或 tar 工具。\n");
                }
            } else {
                printf("下载失败，错误代码: 0x%08X\n请检查网络连接或下载链接是否正确。\n", hr);
                printf("下载链接: %s\n", jdk_url);
                printf("目标文件: %s\n", jdk_zip_file);
                printf("可手动下载文件并将其放置在“dragonwell-21.0.5.0.5+9-GA”目录。\n");
            }
        } else {
            printf("内置JDK已存在。\n");
        }
    }

    char exe_dir[1024];
    get_exe_dir(exe_dir, sizeof(exe_dir));
    char remembered_wireless_ip[256] = "";
    char remembered_device_id[256] = "";
    read_config(exe_dir, remembered_wireless_ip, sizeof(remembered_wireless_ip),
                remembered_device_id, sizeof(remembered_device_id));

    char wireless_ip_addr[256] = "";
    char device_id[256] = "";
    char mode_choice[32];

    while (1) {
        printf("============================\n");
        printf("列出已连接设备：\n");
        system("adb devices");
        printf("============================\n");
        printf("请选择模式：\n");
        printf("  直接回车 = 自动搜索并连接\n");
        printf("  1       = 手动无线模式\n");
        printf("  2       = 有线 ADB 模式\n");
        printf("  3       = 电脑服务端模式（等待手机/电脑连接）\n");
        printf("  exit    = 退出程序\n");
        printf("============================\n");
        printf("请输入选择：");
        if (read_line(mode_choice, sizeof(mode_choice)) <= 0) {
            return 0;
        }

        char command[512];
        int use_remembered_device = 0;

        if (strcmp(mode_choice, "2") == 0) {
            if (remembered_device_id[0] != 0) {
                printf("请输入设备 ID（可直接回车使用上次的 %s，留空使用 -c adb 模式）：", remembered_device_id);
            } else {
                printf("请输入设备 ID（留空使用 -c adb 模式）：");
            }
            if (read_line(device_id, sizeof(device_id)) <= 0) {
                return 0;
            }

            if (device_id[0] == 0 && remembered_device_id[0] != 0) {
                strncpy(device_id, remembered_device_id, sizeof(device_id) - 1);
                device_id[sizeof(device_id) - 1] = 0;
                use_remembered_device = 1;
            }

            if (use_system_java) {
                if (device_id[0] == 0) {
                    snprintf(command, sizeof(command),
                        "java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -c adb");
                } else {
                    snprintf(command, sizeof(command),
                        "java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -c adb -s %s",
                        device_id);
                }
            } else {
                if (device_id[0] == 0) {
                    snprintf(command, sizeof(command),
                        ".\\%s\\bin\\java.exe -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -c adb",
                        jdk_directory);
                } else {
                    snprintf(command, sizeof(command),
                        ".\\%s\\bin\\java.exe -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -c adb -s %s",
                        jdk_directory, device_id);
                }
            }
        } else if (strcmp(mode_choice, "1") == 0) {
            if (remembered_wireless_ip[0] != 0) {
                printf("请输入无线设备的 IP 地址（可直接回车使用上次的 %s）：", remembered_wireless_ip);
            } else {
                printf("请输入无线设备的 IP 地址：");
            }
            if (read_line(wireless_ip_addr, sizeof(wireless_ip_addr)) <= 0) {
                return 0;
            }

            if (wireless_ip_addr[0] == 0 && remembered_wireless_ip[0] != 0) {
                strncpy(wireless_ip_addr, remembered_wireless_ip, sizeof(wireless_ip_addr) - 1);
                wireless_ip_addr[sizeof(wireless_ip_addr) - 1] = 0;
            }

            if (!is_valid_ip(wireless_ip_addr)) {
                printf("无效的IP地址,请检查格式，已返回主菜单。\n");
                continue;
            }

            if (use_system_java) {
                snprintf(command, sizeof(command),
                    "java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -c %s",
                    wireless_ip_addr);
            } else {
                snprintf(command, sizeof(command),
                    ".\\%s\\bin\\java.exe -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -c %s",
                    jdk_directory, wireless_ip_addr);
            }
        } else if (strcmp(mode_choice, "3") == 0) {
            if (use_system_java) {
                snprintf(command, sizeof(command),
                    "java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar --server");
            } else {
                snprintf(command, sizeof(command),
                    ".\\%s\\bin\\java.exe -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar --server",
                    jdk_directory);
            }
        } else {
            // 默认自动搜索
            if (use_system_java) {
                snprintf(command, sizeof(command),
                    "java -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -a");
            } else {
                snprintf(command, sizeof(command),
                    ".\\%s\\bin\\java.exe -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -jar HybridFileXfer.jar -a",
                    jdk_directory);
            }
        }

        int result = system(command);

        // 记住本次使用的设备，断开后回到主菜单可直接沿用
        if (strcmp(mode_choice, "2") == 0) {
            if (!use_remembered_device && device_id[0] != 0) {
                write_config(exe_dir, remembered_wireless_ip, device_id);
            }
        } else if (strcmp(mode_choice, "1") == 0) {
            write_config(exe_dir, wireless_ip_addr, remembered_device_id);
        }

        printf("----------------------------\n");
        if (result == 0) {
            printf("程序已正常结束，已返回主菜单。\n");
        } else {
            printf("程序已结束（返回码 %d），已返回主菜单。\n", result);
        }
    }

    return 0;
}
