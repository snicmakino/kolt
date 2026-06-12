package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.getOrElse
import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.alloc
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.convert
import kotlinx.cinterop.get
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.nativeHeap
import kotlinx.cinterop.plus
import kotlinx.cinterop.pointed
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.toKStringFromUtf16
import kotlinx.cinterop.value
import platform.windows.CancelIo
import platform.windows.CloseHandle
import platform.windows.CreateEventW
import platform.windows.CreateFileW
import platform.windows.DWORDVar
import platform.windows.FILE_ACTION_ADDED
import platform.windows.FILE_ACTION_RENAMED_NEW_NAME
import platform.windows.FILE_ATTRIBUTE_DIRECTORY
import platform.windows.FILE_FLAG_BACKUP_SEMANTICS
import platform.windows.FILE_FLAG_OVERLAPPED
import platform.windows.FILE_LIST_DIRECTORY
import platform.windows.FILE_NOTIFY_CHANGE_DIR_NAME
import platform.windows.FILE_NOTIFY_CHANGE_FILE_NAME
import platform.windows.FILE_NOTIFY_CHANGE_LAST_WRITE
import platform.windows.FILE_NOTIFY_INFORMATION
import platform.windows.FILE_SHARE_DELETE
import platform.windows.FILE_SHARE_READ
import platform.windows.FILE_SHARE_WRITE
import platform.windows.GetFileAttributesW
import platform.windows.GetLastError
import platform.windows.GetOverlappedResult
import platform.windows.HANDLE
import platform.windows.INVALID_FILE_ATTRIBUTES
import platform.windows.INVALID_HANDLE_VALUE
import platform.windows.OPEN_EXISTING
import platform.windows.OVERLAPPED
import platform.windows.ReadDirectoryChangesW
import platform.windows.WAIT_OBJECT_0
import platform.windows.WAIT_TIMEOUT
import platform.windows.WCHARVar
import platform.windows.WaitForSingleObject

// ReadDirectoryChangesW buffer. Sized to comfortably hold a burst of change
// records; oversized so a single directory rescan rarely overflows.
private const val NOTIFY_BUFFER_BYTES = 64 * 1024

@OptIn(ExperimentalForeignApi::class)
private fun notifyFilter(): UInt =
  (FILE_NOTIFY_CHANGE_FILE_NAME or FILE_NOTIFY_CHANGE_DIR_NAME or FILE_NOTIFY_CHANGE_LAST_WRITE)
    .convert()

// Per-directory watch state. The buffer / OVERLAPPED / event live on the native
// heap because ReadDirectoryChangesW is asynchronous: they must outlive each
// re-arm call and stay pinned until close() cancels the I/O.
@OptIn(ExperimentalForeignApi::class)
private class DirWatch(
  val wd: Int,
  val path: String,
  val handle: HANDLE,
  val event: HANDLE,
  val buffer: CPointer<ByteVar>,
  val overlapped: CPointer<OVERLAPPED>,
  val watchSubtree: Boolean,
)

internal class MingwFileWatcher : FileWatcher {

  // wd -> per-directory watch state. Only these wds are exposed in WatchEvent.wd.
  private val watches = mutableMapOf<Int, DirWatch>()
  private var nextWd = 1

  @OptIn(ExperimentalForeignApi::class)
  private fun openDirHandle(path: String): Result<HANDLE, WatchError> {
    val shareMode: UInt = (FILE_SHARE_READ or FILE_SHARE_WRITE or FILE_SHARE_DELETE).convert()
    val flags: UInt = (FILE_FLAG_BACKUP_SEMANTICS or FILE_FLAG_OVERLAPPED).convert()
    val handle =
      CreateFileW(
        path,
        FILE_LIST_DIRECTORY.convert(),
        shareMode,
        null,
        OPEN_EXISTING.convert(),
        flags,
        null,
      )
    if (handle == null || handle == INVALID_HANDLE_VALUE) {
      return Err(WatchError.WatchFailed(path, GetLastError().toInt()))
    }
    return Ok(handle)
  }

  // Re-arm ReadDirectoryChangesW for a watch. The buffer/overlapped are reused
  // across arms; the event auto-resets on a satisfied wait.
  @OptIn(ExperimentalForeignApi::class)
  private fun arm(watch: DirWatch): WatchError? {
    val subtree: Int = if (watch.watchSubtree) 1 else 0
    val ok =
      ReadDirectoryChangesW(
        watch.handle,
        watch.buffer,
        NOTIFY_BUFFER_BYTES.convert(),
        subtree.convert(),
        notifyFilter(),
        null,
        watch.overlapped,
        null,
      )
    if (ok == 0) return WatchError.ReadFailed(GetLastError().toInt())
    return null
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun registerDir(path: String, watchSubtree: Boolean): Result<Int, WatchError> {
    // Dedupe must match the subtree flag too: returning a non-recursive watch for
    // a recursive request would silently drop coverage of the subtree.
    watches.values
      .firstOrNull { it.path == path && it.watchSubtree == watchSubtree }
      ?.let {
        return Ok(it.wd)
      }
    val handle =
      openDirHandle(path).getOrElse {
        return Err(it)
      }
    val event = CreateEventW(null, 0, 0, null)
    if (event == null || event == INVALID_HANDLE_VALUE) {
      val e = GetLastError().toInt()
      CloseHandle(handle)
      return Err(WatchError.WatchFailed(path, e))
    }
    val buffer = nativeHeap.allocArray<ByteVar>(NOTIFY_BUFFER_BYTES)
    val overlapped = nativeHeap.alloc<OVERLAPPED>()
    overlapped.hEvent = event
    val wd = nextWd++
    val watch = DirWatch(wd, path, handle, event, buffer, overlapped.ptr, watchSubtree)
    arm(watch)?.let {
      nativeHeap.free(buffer.rawValue)
      nativeHeap.free(overlapped.rawPtr)
      CloseHandle(event)
      CloseHandle(handle)
      return Err(it)
    }
    watches[wd] = watch
    return Ok(wd)
  }

  override fun addWatch(path: String): Result<Int, WatchError> =
    registerDir(path, watchSubtree = false)

  // bWatchSubtree = TRUE on a single ReadDirectoryChangesW covers the whole tree,
  // so the recursive case is one root handle, not a per-subdir descent.
  override fun addWatchRecursive(directory: String): Result<List<Int>, WatchError> {
    val wd =
      registerDir(directory, watchSubtree = true).getOrElse {
        return Err(it)
      }
    return Ok(listOf(wd))
  }

  override fun pathForWd(wd: Int): String? = watches[wd]?.path

  @OptIn(ExperimentalForeignApi::class)
  override fun pollEvents(timeoutMs: Int): Result<List<WatchEvent>, WatchError> {
    val events = mutableListOf<WatchEvent>()
    // timeoutMs is a TOTAL budget (kqueue/inotify contract), not per-watch: only
    // the first wait may block, every later watch is a zero-timeout probe, so a
    // signaled watch behind an idle one is still drained within the same call.
    var budgetMs = timeoutMs
    for (watch in watches.values.toList()) {
      val waitRc = WaitForSingleObject(watch.event, budgetMs.convert())
      budgetMs = 0
      when (waitRc) {
        WAIT_OBJECT_0.convert<UInt>() -> drain(watch, events)?.let { return Err(it) }
        WAIT_TIMEOUT.convert<UInt>() -> {}
        else -> return Err(WatchError.ReadFailed(GetLastError().toInt()))
      }
    }
    return Ok(events)
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun drain(watch: DirWatch, events: MutableList<WatchEvent>): WatchError? {
    memScoped {
      val bytesReturned = alloc<DWORDVar>()
      val ok = GetOverlappedResult(watch.handle, watch.overlapped, bytesReturned.ptr, 0)
      if (ok == 0) return WatchError.ReadFailed(GetLastError().toInt())
      // bytesReturned == 0 with success means the change burst overflowed the
      // buffer and the OS dropped the details; consumers should rescan. Surfacing
      // that as a synthetic event is a #531 runtime-verification concern.
      if (bytesReturned.value.toInt() > 0) {
        parseRecords(watch, events, bytesReturned.value.toInt())
      }
    }
    // Re-arm so the next pollEvents observes subsequent changes.
    return arm(watch)
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun parseRecords(watch: DirWatch, events: MutableList<WatchEvent>, limit: Int) {
    // FILE_NOTIFY_INFORMATION fixed header: NextEntryOffset + Action + FileNameLength.
    val headerBytes = 12
    var offset = 0
    while (offset + headerBytes <= limit) {
      val recordPtr = (watch.buffer + offset)!!.reinterpret<FILE_NOTIFY_INFORMATION>()
      val record = recordPtr.pointed
      val action = record.Action.toInt()
      val nameLenBytes = record.FileNameLength.toInt()
      // FileName is a variable-length UTF-16 array at the struct tail; length is
      // in BYTES, so the wide-char count is nameLenBytes / 2.
      val name =
        if (nameLenBytes > 0) {
          decodeUtf16(record.FileName, nameLenBytes / 2)
        } else {
          ""
        }
      if (name.isNotEmpty() && !isExcluded(name)) {
        events.add(
          WatchEvent(
            wd = watch.wd,
            name = name,
            isCreate = action == FILE_ACTION_ADDED || action == FILE_ACTION_RENAMED_NEW_NAME,
            isDirectory = isDirectory(watch.path, name),
          )
        )
      }
      val next = record.NextEntryOffset.toInt()
      if (next <= 0) break
      offset += next
    }
  }

  // Filter events whose relative path crosses an excluded directory, matching the
  // inotify/kqueue EXCLUDED_DIRS skip. With bWatchSubtree the OS reports the full
  // tree, so the filter runs here on the relative name.
  private fun isExcluded(name: String): Boolean =
    name.split('\\', '/').any { it in EXCLUDED_DIRS }

  @OptIn(ExperimentalForeignApi::class)
  private fun isDirectory(watchedDir: String, name: String): Boolean {
    val full = "$watchedDir\\$name"
    val attrs = GetFileAttributesW(full)
    if (attrs == INVALID_FILE_ATTRIBUTES) return false
    return attrs and FILE_ATTRIBUTE_DIRECTORY.convert<UInt>() != 0u
  }

  @OptIn(ExperimentalForeignApi::class)
  override fun close() {
    for (watch in watches.values) {
      // CancelIo is asynchronous: the kernel may still write into the OVERLAPPED
      // and buffer until the cancelled I/O completes. Wait for that completion
      // (bWait = 1; the abort status itself is irrelevant) before freeing, or the
      // completion write lands in freed native memory.
      CancelIo(watch.handle)
      memScoped {
        val bytes = alloc<DWORDVar>()
        GetOverlappedResult(watch.handle, watch.overlapped, bytes.ptr, 1)
      }
      CloseHandle(watch.handle)
      CloseHandle(watch.event)
      nativeHeap.free(watch.buffer.rawValue)
      nativeHeap.free(watch.overlapped.rawValue)
    }
    watches.clear()
  }
}

// Decode a UTF-16 run of a known length (FILE_NOTIFY_INFORMATION.FileName is not
// NUL-terminated), copying through a NUL-terminated scratch buffer.
@OptIn(ExperimentalForeignApi::class)
private fun decodeUtf16(start: CPointer<WCHARVar>, count: Int): String =
  memScoped {
    val scratch = allocArray<WCHARVar>(count + 1)
    for (i in 0 until count) {
      scratch[i] = start[i]
    }
    scratch[count] = 0u
    scratch.toKStringFromUtf16()
  }

internal actual fun createFileWatcher(): Result<FileWatcher, WatchError> = Ok(MingwFileWatcher())
