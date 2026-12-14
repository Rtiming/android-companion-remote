// SPDX-License-Identifier: AGPL-3.0-only
package rtime.mobile.module.file_transfer
fun moduleTests() {
    check(FilePolicy.name("中文 report.zip")=="中文 report.zip")
    for(value in listOf("", "..", "../x", "x/y", "x\\y", " x", "x\n", "x\u007f", "a".repeat(181))) check(runCatching {FilePolicy.name(value)}.isFailure)
    check(FilePolicy.limit==512L*1024*1024 && FilePolicy.chunk==262144)
    check(runCatching {FilePolicy.identity("../x")}.isFailure)
    check(FilePolicy.identity("a".repeat(32)).length==32)
}
