# SPDX-License-Identifier: LGPL-3.0-only
"""Keep optional LLD cache I/O failures out of the embedded LLVM fatal path."""
from pathlib import Path


# llvmorg-22.1.8 LTOBackend.cpp makes both AddStream and commit errors fatal.
# Materialize the object in memory (like the uncached LLD backend), then try to
# publish a copy. Never consume an error originating in actual code generation.
_CACHE_STREAM = r"""#include "llvm/ADT/ArrayRef.h"
#include <atomic>

using namespace llvm;

// The JNI gate serializes links. A single link may have many backend workers.
static std::atomic<unsigned> CacheFailures{0};

unsigned llvm::takeJustClangCacheFailures() {
  return CacheFailures.exchange(0, std::memory_order_relaxed);
}

void llvm::recordJustClangCacheFailure() {
  CacheFailures.fetch_add(1, std::memory_order_relaxed);
}

namespace {
// Avoid mmap of entries that may be truncated concurrently. Treat a short
// read as a miss instead of accepting a zero-filled tail from getOpenFile().
std::unique_ptr<MemoryBuffer> readObject(sys::fs::file_t FD, StringRef Path) {
  sys::fs::file_status Status;
  if (sys::fs::status(FD, Status) || !sys::fs::is_regular_file(Status) ||
      !Status.getSize())
    return nullptr;
  auto MB = WritableMemoryBuffer::getNewUninitMemBuffer(Status.getSize(), Path);
  if (!MB)
    return nullptr;
  MutableArrayRef<char> Remaining = MB->getBuffer();
  while (!Remaining.empty()) {
    auto N = sys::fs::readNativeFile(FD, Remaining);
    if (!N) {
      consumeError(N.takeError());
      return nullptr;
    }
    if (!*N)
      return nullptr;
    Remaining = Remaining.drop_front(*N);
  }
  return MB;
}

// Atomic publication in the cache directory. TempFile::keep can fall back to
// copying onto the destination on POSIX. Never expose a partial object here.
bool publishObject(StringRef Path, StringRef Prefix, StringRef Object) {
  StringRef Dir = sys::path::parent_path(Path);
  if (sys::fs::create_directories(Dir))
    return false;
  // Expand '%' only within the basename, never in a caller's directory.
  SmallString<64> Name;
  sys::fs::createUniquePath(Prefix + "-%%%%%%%%%%%%.tmp.o", Name, false);
  SmallString<128> Temp(Dir);
  sys::path::append(Temp, Name);
  int FD;
  if (sys::fs::openFileForWrite(Temp, FD, sys::fs::CD_CreateNew,
                                sys::fs::OF_None,
                                sys::fs::owner_read | sys::fs::owner_write))
    return false;
  raw_fd_ostream Out(FD, /*shouldClose=*/true);
  Out << Object;
  Out.close();
  // raw_fd_ostream will issue a fatal diagnostic during destruction otherwise.
  bool Failed = Out.has_error();
  Out.clear_error();
  if (Failed || sys::fs::rename(Temp, Path)) {
    sys::fs::remove(Temp);
    return false;
  }
  return true;
}

struct CacheStream final : CachedFileStream {
  SmallString<0> Object;
  AddBufferFn AddBuffer;
  std::string ModuleName, Prefix;
  unsigned Task;

  CacheStream(AddBufferFn AddBuffer, StringRef EntryPath, std::string ModuleName,
              StringRef Prefix, unsigned Task)
      : CachedFileStream(nullptr, EntryPath.str()),
        AddBuffer(std::move(AddBuffer)), ModuleName(std::move(ModuleName)),
        Prefix(Prefix.str()), Task(Task) {
    OS = std::make_unique<raw_svector_ostream>(Object);
  }

  Error commit() override {
    if (Error E = CachedFileStream::commit())
      return E;
    OS.reset();
    if (!publishObject(ObjectPathName, Prefix, Object))
      recordJustClangCacheFailure();
    AddBuffer(Task, ModuleName,
              MemoryBuffer::getMemBufferCopy(Object, ObjectPathName));
    return Error::success();
  }
};
} // namespace
"""


_LOOKUP = r"""    auto FD = sys::fs::openNativeFileForRead(EntryPath, sys::fs::OF_UpdateAtime);
    if (FD) {
      auto MB = readObject(*FD, EntryPath);
      sys::fs::closeFile(*FD);
      if (MB) {
        AddBuffer(Task, ModuleName, std::move(MB));
        return AddStreamFn();
      }
      recordJustClangCacheFailure();
    } else if (errorToErrorCode(FD.takeError()) !=
               errc::no_such_file_or_directory) {
      recordJustClangCacheFailure();
    }

    return [=](unsigned Task, const Twine &ModuleName)
               -> Expected<std::unique_ptr<CachedFileStream>> {
      return std::make_unique<CacheStream>(AddBuffer, EntryPath,
                                           ModuleName.str(), TempFilePrefix, Task);
    };
"""


def patch_llvm(source: Path) -> list[str]:
    """Apply once to a clean, pinned LLVM tree and return touched sources."""
    changed = []

    def patch(path, replacements):
        file = source / path
        text = file.read_text(encoding="utf-8")
        for old, new in replacements:
            if isinstance(old, tuple):
                start, end = old
                if text.count(start) != 1 or text.count(end) != 1:
                    raise RuntimeError(f"Unexpected LLVM 22.1.8 {path} around {start!r}")
                old = text[text.index(start):text.index(end, text.index(start))]
            if text.count(old) != 1:
                raise RuntimeError(f"Unexpected LLVM 22.1.8 {path} around {old!r}")
            text = text.replace(old, new)
        file.write_text(text, encoding="utf-8", newline="\n")
        changed.append(path)

    patch("llvm/include/llvm/Support/Caching.h", [
        ("} // namespace llvm", """// Only for the serialized JustClang link boundary.
unsigned takeJustClangCacheFailures();
void recordJustClangCacheFailure();
} // namespace llvm"""),
    ])
    patch("llvm/lib/Support/Caching.cpp", [
        ("using namespace llvm;", _CACHE_STREAM),
        ("const Twine &CacheNameRef,", "const Twine & /*CacheNameRef*/,"),
        ("CacheName, TempFilePrefix, CacheDirectoryPath;", "TempFilePrefix, CacheDirectoryPath;"),
        ("  CacheNameRef.toVector(CacheName);\n", ""),
        (("    SmallString<64> ResultPath;", "  };\n  return FileCache("), _LOOKUP),
    ])
    patch("llvm/lib/Support/CachePruning.cpp", [
        ('#include "llvm/Support/CachePruning.h"', '''#include "llvm/Support/CachePruning.h"
#include "llvm/Support/Caching.h"'''),
        # Raw linker arguments can also reach the parser. Report malformed
        # options as errors before cache_size[_bytes] calls Value.back().
        ("    std::tie(Key, Value) = P.first.split('=');", """    std::tie(Key, Value) = P.first.split('=');
    if (Value.empty())
      return make_error<StringError>("Missing cache policy value for " + Key,
                                     inconvertibleErrorCode());"""),
        ("tolower(Value.back())", "tolower(static_cast<unsigned char>(Value.back()))"),
        ("  raw_fd_ostream Out(TimestampFile.str(), EC, sys::fs::OF_None);", """  raw_fd_ostream Out(TimestampFile.str(), EC, sys::fs::OF_None);
  if (!EC)
    Out.close();
  if (EC || Out.has_error()) {
    Out.clear_error();
    recordJustClangCacheFailure();
  }"""),
        (("      auto EC = ErrOrSpaceInfo.getError();", "    }\n    sys::fs::space_info SpaceInfo"),
         "      recordJustClangCacheFailure();\n      return false;\n"),
    ])
    # wasm::BitcodeCompiler also needs the module name on the cache callback
    # path. Otherwise all cached objects can receive the same synthetic name.
    patch("lld/wasm/LTO.cpp", [
        ("files[task] = std::move(mb);", """files[task] = std::move(mb);
                               filenames[task] = moduleName.str();"""),
    ])
    return changed
