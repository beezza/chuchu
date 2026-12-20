//! Builds PRoot and its loader for Android, for the in-app Linux environment.
//!
//! Apps targeting API 29+ may not execve() files in their data directory, so the
//! Linux rootfs cannot be run directly. PRoot is packaged as lib*.so in the APK
//! (the only app files Android lets an app execute) and runs the rootfs's programs
//! by having its loader map them instead of execve()ing them. The loader is built
//! unbundled (PROOT_UNBUNDLE_LOADER) because the bundled one is written to a temp
//! file and executed from there, which that same rule forbids; the app points
//! PROOT_LOADER at the packaged copy.

const std = @import("std");

const proot_sources: []const []const u8 = &.{
    "cli/cli.c",
    "cli/proot.c",
    "cli/note.c",
    "execve/enter.c",
    "execve/exit.c",
    "execve/shebang.c",
    "execve/elf.c",
    "execve/ldso.c",
    "execve/auxv.c",
    "execve/aoxp.c",
    "path/binding.c",
    "path/glue.c",
    "path/canon.c",
    "path/f2fs-bug.c",
    "path/path.c",
    "path/proc.c",
    "path/temp.c",
    "syscall/seccomp.c",
    "syscall/syscall.c",
    "syscall/chain.c",
    "syscall/enter.c",
    "syscall/exit.c",
    "syscall/sysnum.c",
    "syscall/socket.c",
    "syscall/heap.c",
    "syscall/rlimit.c",
    "syscall/pipe_shadow.c",
    "syscall/netlink_fds.c",
    "tracee/tracee.c",
    "tracee/mem.c",
    "tracee/reg.c",
    "tracee/event.c",
    "tracee/seccomp.c",
    "tracee/statx.c",
    "ptrace/ptrace.c",
    "ptrace/user.c",
    "ptrace/wait.c",
    "extension/extension.c",
    "extension/ashmem_memfd/ashmem_memfd.c",
    "extension/kompat/kompat.c",
    "extension/fake_id0/chown.c",
    "extension/fake_id0/getsockopt.c",
    "extension/fake_id0/sendmsg.c",
    "extension/fake_id0/socket.c",
    "extension/fake_id0/open.c",
    "extension/fake_id0/unlink.c",
    "extension/fake_id0/rename.c",
    "extension/fake_id0/chmod.c",
    "extension/fake_id0/utimensat.c",
    "extension/fake_id0/access.c",
    "extension/fake_id0/exec.c",
    "extension/fake_id0/link.c",
    "extension/fake_id0/symlink.c",
    "extension/fake_id0/mk.c",
    "extension/fake_id0/stat.c",
    "extension/fake_id0/helper_functions.c",
    "extension/fake_id0/fake_id0.c",
    "extension/hidden_files/hidden_files.c",
    "extension/mountinfo/mountinfo.c",
    "extension/port_switch/port_switch.c",
    "extension/sysvipc/sysvipc.c",
    "extension/sysvipc/sysvipc_msg.c",
    "extension/sysvipc/sysvipc_sem.c",
    "extension/sysvipc/sysvipc_shm.c",
    "extension/link2symlink/link2symlink.c",
    "extension/fix_symlink_size/fix_symlink_size.c",
};

const proot_flags: []const []const u8 = &.{
    "-D_FILE_OFFSET_BITS=64",
    "-D_GNU_SOURCE",
    // Never used: the app always sets PROOT_LOADER. A path that cannot exist makes
    // a missing variable fail loudly instead of running some other loader.
    "-DPROOT_UNBUNDLE_LOADER=\"/chuchu-proot-loader-unset\"",
    // A few extension files call strcmp/memset without <string.h>; GCC only warns,
    // newer clang errors. The builtins have the right signatures either way.
    "-Wno-error=implicit-function-declaration",
    "-Wno-implicit-function-declaration",
    "-fno-sanitize=undefined",
};

/// Fixed addresses the loader is linked at, from PRoot's arch.h (LOADER_ADDRESS):
/// they keep it clear of where PRoot maps the tracee's program and interpreter.
fn loaderAddress(arch: std.Target.Cpu.Arch) u64 {
    return switch (arch) {
        .aarch64 => 0x5400000000,
        .x86_64 => 0x600000000000,
        .arm => 0x20000000,
        else => std.debug.panic("PRoot loader: unsupported architecture {s}", .{@tagName(arch)}),
    };
}

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{});
    const optimize = b.standardOptimizeOption(.{});
    const libc_file = b.option(std.Build.LazyPath, "libc_file", "Android NDK libc configuration file");

    const proot_upstream = b.dependency("proot_upstream", .{});
    const talloc_upstream = b.dependency("talloc_upstream", .{});
    // Zig strips the tarball's single top-level talloc-2.4.4/ directory on fetch.
    const talloc_root = talloc_upstream.path(".");

    const loader = buildLoader(b, target, proot_upstream);
    b.installArtifact(loader);

    const talloc = buildTalloc(b, target, optimize, libc_file, talloc_root);
    const proot = buildProot(b, target, optimize, libc_file, proot_upstream, talloc_root, talloc);
    if (target.result.cpu.arch == .aarch64) {
        proot.root_module.addCSourceFile(.{
            .file = loaderInfoSource(b, loader),
            .flags = proot_flags,
        });
    }
    b.installArtifact(proot);
}

fn buildTalloc(
    b: *std.Build,
    target: std.Build.ResolvedTarget,
    optimize: std.lang.Optimize,
    libc_file: ?std.Build.LazyPath,
    root: std.Build.LazyPath,
) *std.Build.Step.Compile {
    const lib = b.addLibrary(.{
        .name = "talloc",
        .linkage = .static,
        .root_module = b.createModule(.{
            .target = target,
            .optimize = optimize,
            .link_libc = true,
            .pic = true,
        }),
    });
    if (libc_file) |path| lib.setLibCFile(path);

    // replace.h includes "config.h"; give it the hand-written one under that name.
    const config = b.addWriteFiles();
    _ = config.addCopyFile(b.path("talloc_config.h"), "config.h");
    lib.root_module.addIncludePath(config.getDirectory());
    lib.root_module.addIncludePath(root.path(b, "lib/replace"));
    lib.root_module.addIncludePath(root);
    const flags: []const []const u8 = &.{ "-D__STDC_WANT_LIB_EXT1__=1", "-fno-sanitize=undefined" };
    lib.root_module.addCSourceFile(.{ .file = root.path(b, "talloc.c"), .flags = flags });
    lib.root_module.addCSourceFile(.{ .file = b.path("talloc_compat.c"), .flags = flags });
    return lib;
}

fn buildProot(
    b: *std.Build,
    target: std.Build.ResolvedTarget,
    optimize: std.lang.Optimize,
    libc_file: ?std.Build.LazyPath,
    upstream: *std.Build.Dependency,
    talloc_root: std.Build.LazyPath,
    talloc: *std.Build.Step.Compile,
) *std.Build.Step.Compile {
    const exe = b.addExecutable(.{
        .name = "proot",
        .root_module = b.createModule(.{
            .target = target,
            .optimize = optimize,
            .link_libc = true,
            .strip = true,
            .pic = true,
        }),
    });
    if (libc_file) |path| exe.setLibCFile(path);
    // Android only runs position-independent executables.
    exe.pie = true;
    // 16 KB page devices (Android 15+) refuse ELF segments aligned to 4 KB.
    exe.link_z_max_page_size = 16384;

    // build.h is what PRoot's makefile generates from feature probes. Both features
    // exist on every kernel Android 7+ ships (3.18+), and VERSION names the pinned
    // commit's tag so `proot --version` stays meaningful without .git.
    const generated = b.addWriteFiles();
    _ = generated.add("build.h",
        \\#ifndef BUILD_H
        \\#define BUILD_H
        \\#undef VERSION
        \\#define VERSION "5.1.107-chuchu"
        \\#define HAVE_PROCESS_VM
        \\#define HAVE_SECCOMP_FILTER
        \\#endif
        \\
    );
    exe.root_module.addIncludePath(generated.getDirectory());
    exe.root_module.addIncludePath(upstream.path("src"));
    exe.root_module.addIncludePath(talloc_root);
    exe.root_module.addCSourceFiles(.{
        .root = upstream.path("src"),
        .files = proot_sources,
        .flags = proot_flags,
    });
    exe.root_module.linkLibrary(talloc);
    return exe;
}

/// The loader runs before any libc exists in the tracee: freestanding, static and
/// linked at a fixed address.
fn buildLoader(
    b: *std.Build,
    target: std.Build.ResolvedTarget,
    upstream: *std.Build.Dependency,
) *std.Build.Step.Compile {
    const exe = b.addExecutable(.{
        .name = "proot-loader",
        .linkage = .static,
        .root_module = b.createModule(.{
            .target = freestandingTarget(b, target),
            // Upstream builds it with -O2 regardless of PRoot's own flags.
            .optimize = .ReleaseFast,
            .link_libc = false,
            .strip = false,
            .pic = true,
            .stack_protector = false,
            .stack_check = false,
            .unwind_tables = .none,
            .sanitize_c = .off,
        }),
    });
    exe.pie = false;
    exe.bundle_compiler_rt = false;
    exe.image_base = loaderAddress(target.result.cpu.arch);
    exe.build_id = .none;
    exe.link_z_max_page_size = 16384;
    // Nothing in the loader calls pokedata_workaround (arm64): PRoot jumps to it
    // from outside, so section GC would drop it.
    exe.link_gc_sections = false;
    exe.root_module.addIncludePath(upstream.path("src"));
    const flags: []const []const u8 = &.{ "-ffreestanding", "-fno-sanitize=undefined" };
    exe.root_module.addCSourceFile(.{ .file = upstream.path("src/loader/loader.c"), .flags = flags });
    exe.root_module.addAssemblyFile(upstream.path("src/loader/assembly.S"));
    return exe;
}

/// The Android target without its libc: Zig only links Android executables
/// dynamically against bionic, and the loader must not use any libc.
fn freestandingTarget(b: *std.Build, target: std.Build.ResolvedTarget) std.Build.ResolvedTarget {
    var query = target.query;
    query.abi = if (target.result.cpu.arch == .arm) .eabi else .none;
    query.android_api_level = null;
    return b.resolveTargetQuery(query);
}

fn loaderInfoSource(b: *std.Build, loader: *std.Build.Step.Compile) std.Build.LazyPath {
    const tool = b.addExecutable(.{
        .name = "proot-loader-info",
        .root_module = b.createModule(.{
            .root_source_file = b.path("loader_info.zig"),
            .target = b.graph.host,
        }),
    });
    const run = b.addRunArtifact(tool);
    run.addArtifactArg(loader);
    return run.addOutputFileArg("loader-info.c");
}
