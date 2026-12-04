#include <cerrno>
#include <jni.h>
#include <unistd.h>

#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>

// Success returns an owned descriptor, byte count, or zero as specified by the
// operation. Failure returns -errno unless JNI is already raising an exception.
#define SOCKET_METHOD(name) Java_com_termux_shared_net_socket_local_LocalSocketManager_##name

static int read_address(JNIEnv *env, jbyteArray path, sockaddr_un &address)
{
    if (path == nullptr) return -EINVAL;
    const jsize length = env->GetArrayLength(path);
    if (length <= 0 || static_cast<size_t>(length) >= sizeof(address.sun_path)) return -ENAMETOOLONG;
    address.sun_family = AF_UNIX;
    env->GetByteArrayRegion(path, 0, length, reinterpret_cast<jbyte *>(address.sun_path));
    if (env->ExceptionCheck()) return -EINVAL;
    // A leading NUL denotes an abstract socket. Preserve its legacy zero-padded address.
    if (address.sun_path[0] != '/' && address.sun_path[0] != '\0') return -EINVAL;
    if (address.sun_path[0] == '/') {
        for (jsize index = 0; index < length; index++) {
            if (address.sun_path[index] == '\0') return -EINVAL;
        }
    }
    return 0;
}

extern "C" JNIEXPORT jboolean JNICALL SOCKET_METHOD(isStaleFilesystemSocket)(
        JNIEnv *env, jclass, jbyteArray path)
{
    sockaddr_un address{};
    if (read_address(env, path, address) < 0 || address.sun_path[0] != '/') return JNI_FALSE;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_NONBLOCK | SOCK_CLOEXEC, 0);
    if (fd < 0) return JNI_FALSE;
    int status;
    do {
        status = connect(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address));
    } while (status < 0 && errno == EINTR);
    bool stale = status < 0 && errno == ECONNREFUSED;
    close(fd);
    return stale ? JNI_TRUE : JNI_FALSE;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(createServerSocket)(
        JNIEnv *env, jclass, jbyteArray path, jint backlog)
{
    if (backlog < 1 || backlog > 500) return -EINVAL;
    sockaddr_un address{};
    int status = read_address(env, path, address);
    if (status < 0) return status;
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    if (fd < 0) return -errno;
    if (bind(fd, reinterpret_cast<sockaddr *>(&address), sizeof(address)) < 0 || listen(fd, backlog) < 0) {
        const int error = errno;
        close(fd);
        return -error;
    }
    return fd;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(closeSocket)(JNIEnv *, jclass, jint fd)
{
    // Linux closes the descriptor even if close returns EINTR.
    return close(fd) == 0 ? 0 : -errno;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(shutdownSocket)(JNIEnv *, jclass, jint fd)
{
    int status;
    do {
        status = shutdown(fd, SHUT_RDWR);
    } while (status < 0 && errno == EINTR);
    return status == 0 ? 0 : -errno;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(accept)(JNIEnv *, jclass, jint fd)
{
    int client;
    do {
        client = accept4(fd, nullptr, nullptr, SOCK_CLOEXEC);
    } while (client < 0 && (errno == EINTR || errno == ECONNABORTED));
    return client >= 0 ? client : -errno;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(read)(
        JNIEnv *env, jclass, jint fd, jbyteArray buffer)
{
    if (buffer == nullptr) return -EINVAL;
    const jsize capacity = env->GetArrayLength(buffer);
    if (capacity == 0) return 0;
    jbyte *data = env->GetByteArrayElements(buffer, nullptr);
    if (data == nullptr) return -ENOMEM;
    ssize_t received;
    do {
        received = read(fd, data, capacity);
    } while (received < 0 && errno == EINTR);
    const int error = errno;
    env->ReleaseByteArrayElements(buffer, data, received < 0 ? JNI_ABORT : 0);
    return received < 0 ? -error : static_cast<jint>(received);
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(send)(
        JNIEnv *env, jclass, jint fd, jbyteArray buffer)
{
    if (buffer == nullptr) return -EINVAL;
    const jsize length = env->GetArrayLength(buffer);
    if (length == 0) return 0;
    jbyte *data = env->GetByteArrayElements(buffer, nullptr);
    if (data == nullptr) return -ENOMEM;
    int error = 0;
    for (jsize sent = 0; sent < length;) {
        ssize_t count = send(fd, data + sent, length - sent, MSG_NOSIGNAL);
        if (count < 0 && errno == EINTR) continue;
        if (count <= 0) {
            error = count < 0 ? errno : EIO;
            break;
        }
        sent += static_cast<jsize>(count);
    }
    env->ReleaseByteArrayElements(buffer, data, JNI_ABORT);
    return -error;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(setTimeouts)(
        JNIEnv *, jclass, jint fd, jint milliseconds)
{
    if (milliseconds <= 0) return -EINVAL;
    const timeval timeout{milliseconds / 1000, (milliseconds % 1000) * 1000};
    if (setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) < 0 ||
        setsockopt(fd, SOL_SOCKET, SO_SNDTIMEO, &timeout, sizeof(timeout)) < 0) return -errno;
    return 0;
}

extern "C" JNIEXPORT jint JNICALL SOCKET_METHOD(readPeerCredentials)(
        JNIEnv *env, jclass, jint fd, jintArray output)
{
    if (output == nullptr || env->GetArrayLength(output) != 3) return -EINVAL;
    ucred peer{};
    socklen_t size = sizeof(peer);
    if (getsockopt(fd, SOL_SOCKET, SO_PEERCRED, &peer, &size) < 0) return -errno;
    if (size != sizeof(peer)) return -EIO;
    const jint values[] = {peer.pid, static_cast<jint>(peer.uid), static_cast<jint>(peer.gid)};
    env->SetIntArrayRegion(output, 0, 3, values);
    return 0;
}
