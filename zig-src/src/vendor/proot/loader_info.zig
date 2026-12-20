//! Build-time tool: writes PRoot's loader-info.c for a built loader.
//!
//! On arm64 PRoot sometimes cannot poke a tracee's memory with PTRACE_POKEDATA and
//! instead jumps into a small routine inside the loader. It finds that routine as an
//! offset from the loader's `_start`, which upstream computes with
//! `readelf -s loader | awk -f loader-info.awk`. This does the same from the ELF
//! symbol table so the build needs no binutils.

const std = @import("std");
const elf = std.elf;

pub fn main(init: std.process.Init) !void {
    const arena = init.arena.allocator();
    const io = init.io;
    const args = try init.minimal.args.toSlice(arena);
    if (args.len != 3) std.process.fatal("usage: loader_info LOADER_ELF OUTPUT_C", .{});

    const cwd = std.Io.Dir.cwd();
    const image = try cwd.readFileAlloc(io, args[1], arena, .limited(16 * 1024 * 1024));
    const start = symbolValue(image, "_start") orelse std.process.fatal("{s}: no _start symbol", .{args[1]});
    const workaround = symbolValue(image, "pokedata_workaround") orelse
        std.process.fatal("{s}: no pokedata_workaround symbol", .{args[1]});

    const offset: i64 = @as(i64, @intCast(workaround)) - @as(i64, @intCast(start));
    const source = try std.fmt.allocPrint(
        arena,
        "#include <unistd.h>\nconst ssize_t offset_to_pokedata_workaround={d};\n",
        .{offset},
    );
    try cwd.writeFile(io, .{ .sub_path = args[2], .data = source });
}

/// Value of a named symbol in a little-endian ELF64 image's .symtab, or null.
fn symbolValue(image: []const u8, name: []const u8) ?u64 {
    if (image.len < @sizeOf(elf.Elf64_Ehdr)) return null;
    if (!std.mem.eql(u8, image[0..4], elf.MAGIC)) return null;
    if (image[elf.EI.CLASS] != @backingInt(elf.CLASS.@"64")) return null;

    const header = readStruct(elf.Elf64_Ehdr, image, 0) orelse return null;
    var index: usize = 0;
    while (index < header.e_shnum) : (index += 1) {
        const section_offset = header.e_shoff + index * @as(u64, header.e_shentsize);
        const section = readStruct(elf.Elf64_Shdr, image, section_offset) orelse return null;
        if (section.sh_type != elf.SHT_SYMTAB) continue;

        const strings_offset = header.e_shoff + section.sh_link * @as(u64, header.e_shentsize);
        const strings = readStruct(elf.Elf64_Shdr, image, strings_offset) orelse return null;
        return findInSymtab(image, section, strings, name);
    }
    return null;
}

fn findInSymtab(image: []const u8, symtab: elf.Elf64_Shdr, strtab: elf.Elf64_Shdr, name: []const u8) ?u64 {
    const count = symtab.sh_size / @sizeOf(elf.Elf64_Sym);
    var index: u64 = 0;
    while (index < count) : (index += 1) {
        const symbol = readStruct(elf.Elf64_Sym, image, symtab.sh_offset + index * @sizeOf(elf.Elf64_Sym)) orelse return null;
        const name_start = strtab.sh_offset + symbol.st_name;
        if (name_start >= image.len) continue;
        const symbol_name = std.mem.sliceTo(image[@intCast(name_start)..], 0);
        if (std.mem.eql(u8, symbol_name, name)) return symbol.st_value;
    }
    return null;
}

/// Copies a struct out of the image; ELF offsets need not be aligned for Zig.
fn readStruct(comptime T: type, image: []const u8, offset: u64) ?T {
    if (offset > image.len or image.len - offset < @sizeOf(T)) return null;
    const start: usize = @intCast(offset);
    var value: T = undefined;
    @memcpy(std.mem.asBytes(&value), image[start..][0..@sizeOf(T)]);
    return value;
}
