package fr.pmietlicki.nonetchat

import android.content.Context
import android.os.Process
import android.os.Build
import android.os.UserManager
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.FileDescriptor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Lazy per-claim adapter: resolving the private directory also performs IO. */
internal class FindingAndroidRevocationStore(
    private val context: Context,
    private val account: String,
) : FindingRevocationStore {
    private var owned: FindingRevocationFiles? = null
    private fun files() = owned ?: FindingRevocationFiles(account,
        FindingAndroidRevocationFiles.create(context, account)).also { owned = it }
    override suspend fun read() = withContext(Dispatchers.IO) { files().read() }
    override suspend fun write(value: FindingRevocationJournal.Write) =
        withContext(Dispatchers.IO) { files().write(value) }
}

/** Application-private, no-backup journal for one already-claimed account.
 * The caller owns the profile and serializes all methods on its IO context.
 * No received path, shared-storage fallback, permission prompt or startup write.
 */
internal class FindingAndroidRevocationFiles private constructor(
    context: Context,
    private val account: String,
) : FindingRevocationFilePort {
    private val root = context.applicationContext.noBackupFilesDir.absoluteFile
    private val base = File(root, "finding_revocations_v1")
    private val directory = File(base, account)
    // Public SDK field since API27, stable kernel flag already present in API24.
    // AOSP android-7.0.0_r1 libc/kernel/uapi/asm-generic/fcntl.h: 02000000.
    // Pass it atomically to open; a later fcntl has a child-process inheritance race.
    private val closeOnExec get() = if (Build.VERSION.SDK_INT >= 27) OsConstants.O_CLOEXEC else 0x80000
    companion object {
        fun create(context: Context, account: String): FindingRevocationFilePort {
            require(Regex("^[0-9a-f]{64}$").matches(account))
            check(context.getSystemService(UserManager::class.java)?.isUserUnlocked == true)
            return FindingAndroidRevocationFiles(context.applicationContext, account)
        }
    }
    private fun stat(file: File) = try { Os.lstat(file.path) }
        catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT) null else throw error
        }
    private fun requireDirectory(file: File, androidParent: Boolean = false) {
        val value = stat(file) ?: error("Finding directory unavailable")
        check(OsConstants.S_ISDIR(value.st_mode) && FindingRevocationDirectoryMode.accepts(
            value.st_mode, value.st_uid, value.st_gid, Process.myUid(), Os.getgid(), androidParent))
    }
    private fun directories(create: Boolean): Boolean {
        requireDirectory(root, androidParent = true)
        for (file in listOf(base, directory)) {
            if (stat(file) == null) {
                if (!create) return false
                Os.mkdir(file.path, 0x1c0) // 0700, this private namespace only.
            }
            requireDirectory(file) // lstat rejects a substituted symbolic link.
        }
        return true
    }
    private fun file(name: String): File {
        FindingRevocationFilename.decode(account, name)
        return File(directory, name)
    }
    override fun names(): List<String> {
        if (!directories(false)) return emptyList()
        return (directory.list() ?: error("Finding journal unreadable")).toList()
    }
    override fun emptyRegular(name: String): Boolean {
        if (!directories(false)) return false
        val info = stat(file(name)) ?: return false
        return OsConstants.S_ISREG(info.st_mode) && info.st_uid == Process.myUid() &&
            info.st_size == 0L && info.st_mode and 0x3f == 0
    }
    private fun withFd(fd: FileDescriptor, action: (FileDescriptor) -> Unit) {
        var failure: Throwable? = null
        try { action(fd) }
        catch (error: Throwable) { failure = error; throw error }
        finally {
            // Linux close(2) releases the descriptor before reporting IO/EINTR.
            // Never retry an integer that another owner may already have reused.
            try { Os.close(fd) }
            catch (error: Throwable) {
                if (failure != null) failure.addSuppressed(error) else throw error
            }
        }
    }
    override fun createEmptyExclusive(name: String) {
        directories(true)
        val path = file(name)
        withFd(Os.open(path.path, OsConstants.O_CREAT or OsConstants.O_EXCL or
            OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW or closeOnExec,
            0x180)) { fd -> // 0600, no payload and no truncation of an existing record.
            val info = Os.fstat(fd)
            check(OsConstants.S_ISREG(info.st_mode) && info.st_uid == Process.myUid() && info.st_size == 0L)
            Os.fsync(fd)
        }
    }
    override fun remove(name: String) {
        check(emptyRegular(name))
        Os.remove(file(name).path)
    }
    override fun sync() {
        if (!directories(false)) return
        val entries = names()
        check(entries.size <= 1000) // FindingPolicy.maximumWork, not a new budget.
        for (name in entries) {
            check(emptyRegular(name))
            withFd(Os.open(file(name).path, OsConstants.O_RDWR or OsConstants.O_NOFOLLOW or
                closeOnExec, 0)) { fd ->
                val info = Os.fstat(fd)
                check(OsConstants.S_ISREG(info.st_mode) && info.st_uid == Process.myUid() && info.st_size == 0L)
                Os.fsync(fd)
            }
        }
        // Newly created account/base directory entries need their parents too.
        for (path in listOf(directory, base, root)) {
            withFd(Os.open(path.path, OsConstants.O_RDONLY or
                OsConstants.O_NOFOLLOW or closeOnExec, 0)) { fd ->
                val info = Os.fstat(fd)
                check(OsConstants.S_ISDIR(info.st_mode) && FindingRevocationDirectoryMode.accepts(
                    info.st_mode, info.st_uid, info.st_gid, Process.myUid(), Os.getgid(), path == root))
                Os.fsync(fd)
            }
        }
    }
}
