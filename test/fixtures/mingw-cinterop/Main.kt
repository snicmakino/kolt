import kotlin.system.exitProcess
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.sizeOf
import libarchive.archive_read_free
import libarchive.archive_read_new
import libcurl.curl_easy_cleanup
import libcurl.curl_easy_init
import un.sockaddr_un

@OptIn(ExperimentalForeignApi::class)
fun main() {
  val curl = curl_easy_init()
  if (curl == null) {
    println("curl_easy_init failed")
    exitProcess(1)
  }
  curl_easy_cleanup(curl)

  val archive = archive_read_new()
  if (archive == null) {
    println("archive_read_new failed")
    exitProcess(1)
  }
  archive_read_free(archive)

  if (sizeOf<sockaddr_un>() != 110L) {
    println("Unexpected Windows sockaddr_un size")
    exitProcess(1)
  }

  println("Windows cinterop smoke passed")
}
