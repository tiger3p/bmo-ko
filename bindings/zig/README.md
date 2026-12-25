# BMO-ko Zig 패키지 (`bmo_ko`)

Zig `0.15` 이상 프로젝트에서 공식 패키지 매니저(`zig fetch`)로 설치해 바로 사용할 수 있는 래퍼입니다. 타겟 OS(`macOS arm64`, `Linux x86_64/arm64`, `Windows x86_64`)에 맞는 프리빌트 `libbmo`와 모델 데이터를 빌드 시 자동으로 가져와 연결합니다.

## 1. 의존성 추가

```bash
zig fetch --save git+https://github.com/tiger3p/bmo-ko
```

`build.zig`에서 `bmo` 모듈을 연결합니다:

```zig
const bmo_dep = b.dependency("bmo_ko", .{
    .target = target,
    .optimize = optimize,
});
exe.root_module.addImport("bmo", bmo_dep.module("bmo"));
```

## 2. 사용 예제

```zig
const std = @import("std");
const bmo = @import("bmo");

pub fn main() !void {
    // 번들 모델로 초기화 (스레드 간 공유 가능)
    var az = try bmo.openBundled();
    defer az.deinit();

    // 스레드별 재사용 워크스페이스
    var ws = try bmo.Workspace.init();
    defer ws.deinit();

    const toks = try az.analyze(&ws, "하늘을 나는 새가 보인다", .none);
    for (toks, 0..) |tk, i| {
        if (i > 0) std.debug.print(" ", .{});
        std.debug.print("{s}/{s}", .{ tk.form(), tk.posName() });
    }
    std.debug.print("\n", .{});
}
```

## 3. 빌드 옵션

- **`bundle_models`** *(기본값: `true`)*: `false`로 지정(`b.dependency("bmo_ko", .{ ..., .bundle_models = false })`)하면 모델 바이너리를 실행 파일에 내장하지 않습니다. 이 경우 64바이트 정렬된 `bmo_lex.bin`, `bmo_model.bin` 버퍼를 직접 매핑해 `bmo.Analyzer.initFromBytes(lex_bytes, model_bytes)`로 열면 됩니다.
- **`lib_dir`** *(선택)*: 로컬에 별도로 배치한 `libbmo` 디렉터리를 지정할 때 사용합니다.
- **Windows 참고**: Windows(`x86_64`)에서는 링크 시 `bmo.lib`가 자동 연결되며, 배포 실행 시 같은 폴더 또는 `PATH`에 `bmo.dll`을 함께 배치하세요.
