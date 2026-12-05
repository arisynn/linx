#include <jni.h>
#include <android/log.h>
#include <errno.h>
#include <fcntl.h>
#include <signal.h>
#include <stdlib.h>
#include <string.h>
#include <sys/ioctl.h>
#include <sys/wait.h>
#include <termios.h>
#include <unistd.h>

#include <string>
#include <vector>

#define LOG_TAG "LinxPTY"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, LOG_TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, LOG_TAG, __VA_ARGS__)

namespace {

std::vector<std::string> jStringArrayToVector(JNIEnv* env, jobjectArray arr) {
    std::vector<std::string> result;
    if (!arr) return result;
    jsize len = env->GetArrayLength(arr);
    result.reserve(static_cast<size_t>(len));
    for (jsize i = 0; i < len; ++i) {
        auto jstr = static_cast<jstring>(env->GetObjectArrayElement(arr, i));
        if (jstr) {
            const char* chars = env->GetStringUTFChars(jstr, nullptr);
            if (chars) {
                result.emplace_back(chars);
                env->ReleaseStringUTFChars(jstr, chars);
            }
            env->DeleteLocalRef(jstr);
        }
    }
    return result;
}

}  // namespace

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeCreateSubprocess(
    JNIEnv* env,
    jclass,
    jstring jCmd,
    jobjectArray jArgs,
    jobjectArray jEnv,
    jstring jCwd,
    jint rows,
    jint cols,
    jintArray jOutPid) {

    const char* cCmd = env->GetStringUTFChars(jCmd, nullptr);
    const char* cCwd = env->GetStringUTFChars(jCwd, nullptr);
    std::string cmd = cCmd ? cCmd : "/system/bin/sh";
    std::string cwd = cCwd ? cCwd : "/";
    if (cCmd) env->ReleaseStringUTFChars(jCmd, cCmd);
    if (cCwd) env->ReleaseStringUTFChars(jCwd, cCwd);

    auto argsVec = jStringArrayToVector(env, jArgs);
    auto envVec = jStringArrayToVector(env, jEnv);

    int masterFd = posix_openpt(O_RDWR | O_NOCTTY);
    if (masterFd < 0) {
        LOGE("posix_openpt failed: %s", strerror(errno));
        return -1;
    }
    if (grantpt(masterFd) != 0 || unlockpt(masterFd) != 0) {
        LOGE("grantpt/unlockpt failed: %s", strerror(errno));
        close(masterFd);
        return -1;
    }

    char slaveName[128];
    if (ptsname_r(masterFd, slaveName, sizeof(slaveName)) != 0) {
        LOGE("ptsname_r failed: %s", strerror(errno));
        close(masterFd);
        return -1;
    }

    struct winsize ws{};
    ws.ws_row = static_cast<unsigned short>(rows > 0 ? rows : 24);
    ws.ws_col = static_cast<unsigned short>(cols > 0 ? cols : 80);
    ioctl(masterFd, TIOCSWINSZ, &ws);

    pid_t pid = fork();
    if (pid < 0) {
        LOGE("fork failed: %s", strerror(errno));
        close(masterFd);
        return -1;
    }

    if (pid == 0) {
        close(masterFd);
        setsid();

        int slaveFd = open(slaveName, O_RDWR);
        if (slaveFd < 0) {
            _exit(126);
        }
        ioctl(slaveFd, TIOCSCTTY, 0);

        struct termios tios{};
        if (tcgetattr(slaveFd, &tios) == 0) {
            tios.c_iflag |= IUTF8;
            tcsetattr(slaveFd, TCSANOW, &tios);
        }

        dup2(slaveFd, STDIN_FILENO);
        dup2(slaveFd, STDOUT_FILENO);
        dup2(slaveFd, STDERR_FILENO);
        if (slaveFd > STDERR_FILENO) {
            close(slaveFd);
        }

        signal(SIGPIPE, SIG_DFL);
        signal(SIGINT, SIG_DFL);
        signal(SIGQUIT, SIG_DFL);

        if (!cwd.empty()) {
            chdir(cwd.c_str());
        }

        std::vector<char*> argv;
        argv.reserve(argsVec.size() + 2);
        if (argsVec.empty()) {
            argv.push_back(const_cast<char*>(cmd.c_str()));
        } else {
            for (auto& a : argsVec) argv.push_back(const_cast<char*>(a.c_str()));
        }
        argv.push_back(nullptr);

        std::vector<char*> envp;
        envp.reserve(envVec.size() + 1);
        for (auto& e : envVec) envp.push_back(const_cast<char*>(e.c_str()));
        envp.push_back(nullptr);

        execve(cmd.c_str(), argv.data(), envp.data());
        _exit(127);
    }

    if (jOutPid && env->GetArrayLength(jOutPid) > 0) {
        jint pidVal = static_cast<jint>(pid);
        env->SetIntArrayRegion(jOutPid, 0, 1, &pidVal);
    }

    LOGI("Spawned PTY subprocess pid=%d cmd=%s fd=%d (%dx%d)", pid, cmd.c_str(), masterFd, cols, rows);
    return masterFd;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeSetPtyWindowSize(
    JNIEnv*, jclass, jint fd, jint rows, jint cols) {
    if (fd < 0) return;
    struct winsize ws{};
    ws.ws_row = static_cast<unsigned short>(rows > 0 ? rows : 24);
    ws.ws_col = static_cast<unsigned short>(cols > 0 ? cols : 80);
    ioctl(fd, TIOCSWINSZ, &ws);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeRead(
    JNIEnv* env, jclass, jint fd, jbyteArray buffer) {
    if (fd < 0 || !buffer) return -1;
    jsize len = env->GetArrayLength(buffer);
    if (len <= 0) return 0;
    std::vector<jbyte> tmp(static_cast<size_t>(len));
    ssize_t n = read(fd, tmp.data(), static_cast<size_t>(len));
    if (n > 0) {
        env->SetByteArrayRegion(buffer, 0, static_cast<jsize>(n), tmp.data());
    }
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeWrite(
    JNIEnv* env, jclass, jint fd, jbyteArray data, jint length) {
    if (fd < 0 || !data || length <= 0) return -1;
    jbyte* bytes = env->GetByteArrayElements(data, nullptr);
    if (!bytes) return -1;
    ssize_t n = write(fd, bytes, static_cast<size_t>(length));
    env->ReleaseByteArrayElements(data, bytes, JNI_ABORT);
    return static_cast<jint>(n);
}

extern "C" JNIEXPORT jint JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeWaitFor(
    JNIEnv*, jclass, jint pid) {
    if (pid <= 0) return -1;
    int status = 0;
    if (waitpid(static_cast<pid_t>(pid), &status, 0) < 0) return -1;
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return 0;
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeKillProcess(
    JNIEnv*, jclass, jint pid, jint sig) {
    if (pid > 0) {
        kill(-static_cast<pid_t>(pid), sig);
        kill(static_cast<pid_t>(pid), sig);
    }
}

extern "C" JNIEXPORT void JNICALL
Java_dev_linx_app_nativebridge_LinxPtySession_nativeCloseFd(
    JNIEnv*, jclass, jint fd) {
    if (fd >= 0) {
        close(fd);
    }
}
