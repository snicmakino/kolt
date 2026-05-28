package kolt.infra

import com.github.michaelbull.result.Err
import com.github.michaelbull.result.Ok
import com.github.michaelbull.result.Result
import com.github.michaelbull.result.get
import com.github.michaelbull.result.getOrElse
import kotlinx.cinterop.*
import platform.darwin.*
import platform.posix.*

// kqueue dir-fd NOTE_WRITE fires only on entry add/remove/rename of the directory itself, NOT on a
// child's in-place content edit. inotify's dir watch reports IN_MODIFY for children by name, so to
// stay behaviour-equivalent we additionally register a file-fd per regular file and re-key its
// NOTE_WRITE to the parent dir's wd. See research.md "macOS watch 機構: kqueue vs FSEvents".
private val VNODE_FFLAGS: UInt = (NOTE_WRITE or NOTE_DELETE or NOTE_RENAME or NOTE_EXTEND).toUInt()

private class FileEntry(val parentDirWd: Int, val name: String)

internal class KqueueFileWatcher private constructor(private var kq: Int) : FileWatcher {

  // dir wd (== dir fd) -> path. Only these wds are ever exposed in WatchEvent.wd.
  private val dirWdToPath = mutableMapOf<Int, String>()
  // dir wd -> snapshot of immediate child names (used to diff on NOTE_WRITE).
  private val dirSnapshots = mutableMapOf<Int, MutableSet<String>>()
  // file fd (internal id, never exposed as a wd) -> (parent dir wd, basename).
  private val fileFds = mutableMapOf<Int, FileEntry>()
  // reverse index: "dirWd/name" -> file fd, for releasing a file fd when its entry disappears.
  private val fileFdByKey = mutableMapOf<String, Int>()

  companion object {
    @OptIn(ExperimentalForeignApi::class)
    fun create(): Result<KqueueFileWatcher, WatchError> {
      val kq = kqueue()
      if (kq < 0) return Err(WatchError.InitFailed(errno))
      return Ok(KqueueFileWatcher(kq))
    }
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun openEvtOnly(path: String): Result<Int, WatchError> {
    val fd = open(path, O_EVTONLY)
    if (fd < 0) {
      val e = errno
      return if (e == EMFILE || e == ENFILE) {
        Err(WatchError.WatchLimitExceeded(path))
      } else {
        Err(WatchError.WatchFailed(path, e))
      }
    }
    return Ok(fd)
  }

  // Register an already-opened fd for EVFILT_VNODE with the shared fflags.
  @OptIn(ExperimentalForeignApi::class)
  private fun registerVnode(fd: Int, path: String): WatchError? {
    memScoped {
      val ev = alloc<kevent>()
      ev.ident = fd.convert()
      ev.filter = EVFILT_VNODE.toShort()
      ev.flags = (EV_ADD or EV_CLEAR).toUShort()
      ev.fflags = VNODE_FFLAGS
      ev.data = 0
      ev.udata = null
      val ret = kevent(kq, ev.ptr, 1, null, 0, null)
      if (ret < 0) {
        val e = errno
        return if (e == EMFILE || e == ENFILE) {
          WatchError.WatchLimitExceeded(path)
        } else {
          WatchError.WatchFailed(path, e)
        }
      }
    }
    return null
  }

  // Register a regular file's fd under the given parent dir wd. Idempotent on the (dirWd,name) key.
  private fun registerFile(parentDirWd: Int, name: String, path: String): WatchError? {
    val key = "$parentDirWd/$name"
    if (fileFdByKey.containsKey(key)) return null
    val fd =
      openEvtOnly(path).getOrElse {
        return it
      }
    registerVnode(fd, path)?.let {
      platform.posix.close(fd)
      return it
    }
    fileFds[fd] = FileEntry(parentDirWd, name)
    fileFdByKey[key] = fd
    return null
  }

  private fun releaseFile(parentDirWd: Int, name: String) {
    val key = "$parentDirWd/$name"
    val fd = fileFdByKey.remove(key) ?: return
    fileFds.remove(fd)
    platform.posix.close(fd)
  }

  // Open + register a directory fd, return its wd (== fd). Does NOT register children.
  // Idempotent on path: if the directory is already watched, returns the existing wd without
  // opening a second fd. This keeps parity with inotify (inotify_add_watch returns the same wd for
  // an already-watched path), so a freshly created dir that diffDirectory registers AND the common
  // loop's autoAddNewDirs subsequently re-adds via addWatchRecursive is not double-watched (which
  // would leak an fd and double-emit every later change under it).
  private fun registerDir(path: String): Result<Int, WatchError> {
    wdForDirPath(path)?.let { return Ok(it) }
    val fd =
      openEvtOnly(path).getOrElse {
        return Err(it)
      }
    registerVnode(fd, path)?.let {
      platform.posix.close(fd)
      return Err(it)
    }
    dirWdToPath[fd] = path
    return Ok(fd)
  }

  @OptIn(ExperimentalForeignApi::class)
  private fun listEntries(directory: String): MutableSet<String> {
    val entries = mutableSetOf<String>()
    val dir = opendir(directory) ?: return entries
    try {
      while (true) {
        val entry = readdir(dir) ?: break
        val name = entry.pointed.d_name.toKString()
        if (name == "." || name == "..") continue
        entries.add(name)
      }
    } finally {
      closedir(dir)
    }
    return entries
  }

  // Register file-fds for every regular file directly in `directory` and snapshot all child names.
  private fun registerDirChildren(dirWd: Int, directory: String): WatchError? {
    val entries = listEntries(directory)
    for (name in entries) {
      val childPath = "$directory/$name"
      if (isRegularFile(childPath)) {
        registerFile(dirWd, name, childPath)?.let {
          return it
        }
      }
    }
    dirSnapshots[dirWd] = entries
    return null
  }

  override fun addWatch(path: String): Result<Int, WatchError> {
    val dirWd =
      registerDir(path).getOrElse {
        return Err(it)
      }
    registerDirChildren(dirWd, path)?.let {
      return Err(it)
    }
    return Ok(dirWd)
  }

  override fun addWatchRecursive(directory: String): Result<List<Int>, WatchError> {
    val wds = mutableListOf<Int>()
    val rootWd =
      addWatch(directory).getOrElse {
        return Err(it)
      }
    wds.add(rootWd)
    addWatchSubdirs(directory, wds)?.let {
      return Err(it)
    }
    return Ok(wds)
  }

  // Mirrors InotifyWatcher.addWatchSubdirs: walk subdirs with the same EXCLUDED_DIRS skip rule.
  private fun addWatchSubdirs(directory: String, wds: MutableList<Int>): WatchError? {
    val entries = dirSnapshots[wdForDirPath(directory)] ?: listEntries(directory)
    for (name in entries) {
      if (name == "." || name == ".." || name in EXCLUDED_DIRS) continue
      val childPath = "$directory/$name"
      if (!isDirectory(childPath)) continue
      val childWd =
        addWatch(childPath).getOrElse {
          return it
        }
      wds.add(childWd)
      addWatchSubdirs(childPath, wds)?.let {
        return it
      }
    }
    return null
  }

  private fun wdForDirPath(path: String): Int? =
    dirWdToPath.entries.firstOrNull { it.value == path }?.key

  override fun pathForWd(wd: Int): String? = dirWdToPath[wd]

  @OptIn(ExperimentalForeignApi::class)
  override fun pollEvents(timeoutMs: Int): Result<List<WatchEvent>, WatchError> {
    val triggered = mutableListOf<Int>()
    memScoped {
      val maxEvents = 64
      val evList = allocArray<kevent>(maxEvents)
      val ts = alloc<timespec>()
      ts.tv_sec = (timeoutMs / 1000).convert()
      ts.tv_nsec = ((timeoutMs % 1000) * 1_000_000).convert()
      val n = kevent(kq, null, 0, evList, maxEvents, ts.ptr)
      if (n == 0) return Ok(emptyList())
      if (n < 0) {
        val e = errno
        if (e == EINTR) return Ok(emptyList())
        return Err(WatchError.ReadFailed(e))
      }
      for (i in 0 until n) {
        triggered.add(evList[i].ident.toInt())
      }
    }

    val events = mutableListOf<WatchEvent>()
    for (fd in triggered) {
      val dirPath = dirWdToPath[fd]
      if (dirPath != null) {
        diffDirectory(fd, dirPath, events)
        continue
      }
      val fileEntry = fileFds[fd]
      if (fileEntry != null) {
        // In-place content edit of a watched file -> re-key to the parent dir wd + basename so the
        // common loop's name filter (shouldTriggerRebuild) sees it as a child change of the dir.
        events.add(
          WatchEvent(
            wd = fileEntry.parentDirWd,
            name = fileEntry.name,
            isCreate = false,
            isDirectory = false,
          )
        )
      }
    }
    return Ok(events)
  }

  // dir NOTE_WRITE -> rescan and diff against snapshot; emit added (isCreate=true) and removed
  // (isCreate=false) child names, register/release fds for the delta, update the snapshot.
  private fun diffDirectory(dirWd: Int, directory: String, events: MutableList<WatchEvent>) {
    val current = listEntries(directory)
    val previous = dirSnapshots[dirWd] ?: mutableSetOf()

    for (name in current) {
      if (name in previous) continue
      val childPath = "$directory/$name"
      val childIsDir = isDirectory(childPath)
      events.add(WatchEvent(wd = dirWd, name = name, isCreate = true, isDirectory = childIsDir))
      if (childIsDir) {
        if (name !in EXCLUDED_DIRS) {
          // Register the new directory's own fd so a change under it between now and the common
          // loop's autoAddNewDirs (which re-adds it recursively) is not missed. registerDir is
          // idempotent on path, so that subsequent re-add does not double-watch.
          registerDir(childPath).get()?.let { registerDirChildren(it, childPath) }
        }
      } else if (isRegularFile(childPath)) {
        registerFile(dirWd, name, childPath)
      }
    }

    for (name in previous) {
      if (name in current) continue
      val wasDir = wdForDirPath("$directory/$name") != null
      events.add(WatchEvent(wd = dirWd, name = name, isCreate = false, isDirectory = wasDir))
      if (wasDir) {
        releaseDir("$directory/$name")
      } else {
        releaseFile(dirWd, name)
      }
    }

    dirSnapshots[dirWd] = current
  }

  // Release a directory's fd plus every descendant dir/file fd under it. inotify invalidates the
  // whole subtree's wds automatically when a watched dir is removed or renamed; kqueue raw fds do
  // not, so a recursive delete would otherwise leak the descendant fds. Close them explicitly.
  @OptIn(ExperimentalForeignApi::class)
  private fun releaseDir(path: String) {
    val prefix = "$path/"
    val releasedDirWds =
      dirWdToPath.filterValues { it == path || it.startsWith(prefix) }.keys.toList()
    if (releasedDirWds.isEmpty()) return
    val releasedSet = releasedDirWds.toSet()
    val fileFdsToRelease = fileFds.filterValues { it.parentDirWd in releasedSet }.keys.toList()
    for (fd in fileFdsToRelease) {
      val entry = fileFds.remove(fd) ?: continue
      fileFdByKey.remove("${entry.parentDirWd}/${entry.name}")
      platform.posix.close(fd)
    }
    for (wd in releasedDirWds) {
      dirWdToPath.remove(wd)
      dirSnapshots.remove(wd)
      platform.posix.close(wd)
    }
  }

  @OptIn(ExperimentalForeignApi::class)
  override fun close() {
    for (fd in fileFds.keys) platform.posix.close(fd)
    fileFds.clear()
    fileFdByKey.clear()
    for (wd in dirWdToPath.keys) platform.posix.close(wd)
    dirWdToPath.clear()
    dirSnapshots.clear()
    if (kq >= 0) {
      platform.posix.close(kq)
      kq = -1
    }
  }
}

internal actual fun createFileWatcher(): Result<FileWatcher, WatchError> = KqueueFileWatcher.create()

internal actual fun watchLimitHint(): String = "hint: raise the open-file limit with: ulimit -n 4096"
