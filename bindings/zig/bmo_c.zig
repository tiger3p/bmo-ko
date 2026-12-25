//! Zig wrapper (Apache-2.0) over the precompiled `libbmo` C-ABI (`include/bmo.h`).
//! Link against `-lbmo` and add `include/` to your module's include path.
const std = @import("std");

pub const abi_version: u32 = 1;
pub const token_flag_exact_offset: u8 = 1;
pub const token_flag_typo_corrected: u8 = 2;

pub const Status = enum(i32) {
    ok = 0,
    invalid_arg = -1,
    out_of_memory = -2,
    invalid_magic = -3,
    unsupported_version = -4,
    truncated_data = -5,
    unaligned_buffer = -6,
    invalid_format = -7,
    invalid_user_dict = -8,
    input_too_large = -9,
    internal = -10,
};

pub const Error = error{
    InvalidArg,
    OutOfMemory,
    InvalidMagic,
    UnsupportedVersion,
    TruncatedData,
    UnalignedBuffer,
    InvalidFormat,
    InvalidUserDict,
    InputTooLarge,
    Internal,
};

pub const DecompoundMode = enum(u8) {
    none = 0,
    mixed = 1,
    discard = 2,
};

pub const TypoFlag = struct {
    pub const none: u8 = 0;
    pub const basic: u8 = 1 << 0;
    pub const colloquial: u8 = 1 << 1;
    pub const continual: u8 = 1 << 2;
    pub const lengthening: u8 = 1 << 3;
    pub const preset_colloquial: u8 = basic | colloquial;
    pub const preset_full: u8 = basic | colloquial | continual | lengthening;
};

pub const Options = extern struct {
    decompound_mode: u8,
    max_depth: u8,
    typo_mode: u8,
    _reserved: u8,
    min_parent_len: u32,
    max_score_drop: f32,
    min_avg_edge_score: f32,
    min_1char_nng_log_prior: f32,
};

pub const RawToken = extern struct {
    form_ptr: [*]const u8,
    form_len: usize,
    byte_start: u32,
    byte_end: u32,
    position_increment: u16,
    position_length: u16,
    pos: u8,
    flags: u8,
    _reserved: [2]u8,

    pub inline fn form(self: RawToken) []const u8 {
        return self.form_ptr[0..self.form_len];
    }

    pub inline fn posName(self: RawToken) []const u8 {
        var len: usize = 0;
        const ptr = bmo_pos_name(self.pos, &len) orelse return "UNK";
        return ptr[0..len];
    }

    pub inline fn hasExactOffset(self: RawToken) bool {
        return (self.flags & token_flag_exact_offset) != 0;
    }

    pub inline fn isTypoCorrected(self: RawToken) bool {
        return (self.flags & token_flag_typo_corrected) != 0;
    }
};

pub const OpaqueAnalyzer = opaque {};
pub const OpaqueUserDict = opaque {};
pub const OpaqueWorkspace = opaque {};

extern fn bmo_abi_version() u32;
extern fn bmo_simd_backend() [*:0]const u8;
extern fn bmo_options_default() Options;
extern fn bmo_pos_name(pos_id: u8, out_len: ?*usize) ?[*:0]const u8;
extern fn bmo_analyzer_open_bytes(lex_ptr: [*]const u8, lex_len: usize, model_ptr: [*]const u8, model_len: usize, out: *?*OpaqueAnalyzer) i32;
extern fn bmo_analyzer_with_user_dict(base: *const OpaqueAnalyzer, dict: ?*const OpaqueUserDict, out: *?*OpaqueAnalyzer) i32;
extern fn bmo_analyzer_destroy(az: ?*OpaqueAnalyzer) void;
extern fn bmo_user_dict_open_tsv(tsv_ptr: [*]const u8, tsv_len: usize, out: *?*OpaqueUserDict) i32;
extern fn bmo_user_dict_destroy(dict: ?*OpaqueUserDict) void;
extern fn bmo_workspace_create(out: *?*OpaqueWorkspace) i32;
extern fn bmo_workspace_destroy(ws: ?*OpaqueWorkspace) void;
extern fn bmo_analyze(az: *const OpaqueAnalyzer, ws: *OpaqueWorkspace, text_ptr: [*]const u8, text_len: usize, opt: ?*const Options, out_tokens: *?[*]const RawToken, out_count: *usize) i32;

fn checkStatus(code: i32) Error!void {
    return switch (@as(Status, @enumFromInt(code))) {
        .ok => {},
        .invalid_arg => error.InvalidArg,
        .out_of_memory => error.OutOfMemory,
        .invalid_magic => error.InvalidMagic,
        .unsupported_version => error.UnsupportedVersion,
        .truncated_data => error.TruncatedData,
        .unaligned_buffer => error.UnalignedBuffer,
        .invalid_format => error.InvalidFormat,
        .invalid_user_dict => error.InvalidUserDict,
        .input_too_large => error.InputTooLarge,
        .internal => error.Internal,
    };
}

pub const UserDict = struct {
    handle: *OpaqueUserDict,

    pub fn initFromTsv(tsv: []const u8) Error!UserDict {
        var h: ?*OpaqueUserDict = null;
        const ptr: [*]const u8 = if (tsv.len > 0) tsv.ptr else "";
        try checkStatus(bmo_user_dict_open_tsv(ptr, tsv.len, &h));
        return .{ .handle = h.? };
    }

    pub fn deinit(self: *UserDict) void {
        bmo_user_dict_destroy(self.handle);
        self.* = undefined;
    }
};

pub const Workspace = struct {
    handle: *OpaqueWorkspace,

    pub fn init() Error!Workspace {
        var h: ?*OpaqueWorkspace = null;
        try checkStatus(bmo_workspace_create(&h));
        return .{ .handle = h.? };
    }

    pub fn deinit(self: *Workspace) void {
        bmo_workspace_destroy(self.handle);
        self.* = undefined;
    }
};

pub const Analyzer = struct {
    handle: *OpaqueAnalyzer,

    pub fn initFromBytes(lex_bytes: []align(64) const u8, model_bytes: []align(64) const u8) Error!Analyzer {
        if (bmo_abi_version() != abi_version) return error.UnsupportedVersion;
        var h: ?*OpaqueAnalyzer = null;
        try checkStatus(bmo_analyzer_open_bytes(lex_bytes.ptr, lex_bytes.len, model_bytes.ptr, model_bytes.len, &h));
        return .{ .handle = h.? };
    }

    pub fn withUserDict(self: *const Analyzer, ud: ?*const UserDict) Error!Analyzer {
        var h: ?*OpaqueAnalyzer = null;
        try checkStatus(bmo_analyzer_with_user_dict(self.handle, if (ud) |d| d.handle else null, &h));
        return .{ .handle = h.? };
    }

    pub fn deinit(self: *Analyzer) void {
        bmo_analyzer_destroy(self.handle);
        self.* = undefined;
    }

    pub fn analyze(self: *const Analyzer, ws: *Workspace, text: []const u8, mode: DecompoundMode) Error![]const RawToken {
        return self.analyzeWithTypo(ws, text, mode, TypoFlag.none);
    }

    pub fn analyzeWithTypo(
        self: *const Analyzer,
        ws: *Workspace,
        text: []const u8,
        mode: DecompoundMode,
        typo_mode: u8,
    ) Error![]const RawToken {
        var opt = bmo_options_default();
        opt.decompound_mode = @intFromEnum(mode);
        opt.typo_mode = typo_mode;
        return self.analyzeWithOptions(ws, text, opt);
    }

    pub fn analyzeWithOptions(
        self: *const Analyzer,
        ws: *Workspace,
        text: []const u8,
        opt: Options,
    ) Error![]const RawToken {
        var local_opt = opt;
        var ptr: ?[*]const RawToken = null;
        var count: usize = 0;
        const tptr: [*]const u8 = if (text.len > 0) text.ptr else "";
        try checkStatus(bmo_analyze(self.handle, ws.handle, tptr, text.len, &local_opt, &ptr, &count));
        return if (ptr) |p| p[0..count] else &.{};
    }
};

pub const BundledError = Error || error{BundledModelsDisabled};

/// Opens an `Analyzer` using the bundled `bmo-ko-models` weights fetched by Zig's package manager.
/// Returns `error.BundledModelsDisabled` when built with `-Dbundle_models=false`.
pub fn openBundled() BundledError!Analyzer {
    const bundled = @import("bmo_bundled");
    if (!bundled.enabled) return error.BundledModelsDisabled;
    return Analyzer.initFromBytes(&bundled.lex_bytes, &bundled.model_bytes);
}

/// Returns default `Options` (`DecompoundMode.none`, `TypoFlag.none`).
pub fn defaultOptions() Options {
    return bmo_options_default();
}

/// Returns the active runtime SIMD backend name (e.g. `"arm64-sdot"`, `"x86_64-avx512vnni"`, `"x86_64-avx2"`).
pub fn simdBackend() []const u8 {
    return std.mem.span(bmo_simd_backend());
}

test "C-ABI struct layout and bundled inference smoke" {
    try std.testing.expectEqual(@as(usize, 20), @sizeOf(Options));
    try std.testing.expectEqual(@as(u32, abi_version), bmo_abi_version());
    try std.testing.expect(simdBackend().len > 0);

    var az = openBundled() catch |err| switch (err) {
        error.BundledModelsDisabled => return,
        else => return err,
    };
    defer az.deinit();
    var ws = try Workspace.init();
    defer ws.deinit();

    const toks = try az.analyze(&ws, "하늘을 나는 새가 보인다", .none);
    try std.testing.expect(toks.len >= 7);
    try std.testing.expectEqualStrings("하늘", toks[0].form());
    try std.testing.expectEqualStrings("NNG", toks[0].posName());
}
