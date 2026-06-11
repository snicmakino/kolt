package kolt.infra

// mingwX64 is an x86_64-only target, so host detection cannot fail and never
// needs utsname: report a fixed identity. konancOsFromSysname maps "Windows"
// to "windows".
internal actual fun hostUname(): HostUname? = HostUname("Windows", "x86_64")
