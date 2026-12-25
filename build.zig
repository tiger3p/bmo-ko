const std = @import("std");

pub fn build(b: *std.Build) void {
    const target = b.standardTargetOptions(.{});
    const optimize = b.standardOptimizeOption(.{});
    const bundle_models = b.option(bool, "bundle_models", "Embed prebuilt bmo-ko-models weights (default: true)") orelse true;
    const lib_dir = b.option([]const u8, "lib_dir", "Custom directory containing prebuilt libbmo");

    const mod = b.addModule("bmo", .{
        .root_source_file = b.path("bindings/zig/bmo_c.zig"),
        .target = target,
        .optimize = optimize,
        .link_libc = true,
    });
    mod.addIncludePath(b.path("include"));

    if (lib_dir) |custom_dir| {
        const lp: std.Build.LazyPath = .{ .cwd_relative = custom_dir };
        mod.addLibraryPath(lp);
        if (target.result.os.tag != .windows) {
            mod.addRPath(lp);
        }
        mod.linkSystemLibrary("bmo", .{});
    } else {
        const os_tag = target.result.os.tag;
        const arch = target.result.cpu.arch;
        const dep_name: ?[]const u8 = switch (os_tag) {
            .macos => if (arch == .aarch64) "bmo_macos_arm64" else null,
            .linux => switch (arch) {
                .x86_64 => "bmo_linux_x86_64",
                .aarch64 => "bmo_linux_arm64",
                else => null,
            },
            .windows => if (arch == .x86_64) "bmo_windows_x86_64" else null,
            else => null,
        };
        if (dep_name) |dname| {
            if (b.lazyDependency(dname, .{})) |bin_dep| {
                const lib_path = bin_dep.path("lib");
                mod.addLibraryPath(lib_path);
                if (os_tag != .windows) {
                    mod.addRPath(lib_path);
                }
                mod.linkSystemLibrary("bmo", .{});
            }
        }
    }

    const wf = b.addWriteFiles();
    var has_bundled = false;
    if (bundle_models) {
        if (b.lazyDependency("bmo_models", .{})) |mdep| {
            has_bundled = true;
            const gen = wf.add(
                "bmo_bundled.zig",
                \\pub const enabled = true;
                \\pub const lex_bytes align(64) = @embedFile("bmo_lex.bin").*;
                \\pub const model_bytes align(64) = @embedFile("bmo_model.bin").*;
                \\
            );
            const bmod = b.createModule(.{ .root_source_file = gen });
            bmod.addAnonymousImport("bmo_lex.bin", .{ .root_source_file = mdep.path("bmo_lex.bin") });
            bmod.addAnonymousImport("bmo_model.bin", .{ .root_source_file = mdep.path("bmo_model.bin") });
            mod.addImport("bmo_bundled", bmod);
        }
    }
    if (!has_bundled) {
        const gen = wf.add(
            "bmo_bundled.zig",
            \\pub const enabled = false;
            \\pub const lex_bytes align(64) = [_]u8{};
            \\pub const model_bytes align(64) = [_]u8{};
            \\
        );
        mod.addImport("bmo_bundled", b.createModule(.{ .root_source_file = gen }));
    }

    const unit_tests = b.addTest(.{ .root_module = mod });
    const run_tests = b.addRunArtifact(unit_tests);
    const test_step = b.step("test", "Run BMO-ko Zig wrapper tests");
    test_step.dependOn(&run_tests.step);
}
