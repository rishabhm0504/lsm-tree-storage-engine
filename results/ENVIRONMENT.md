# Phase 0 Baseline Environment

## Initial recorded baseline

Captured: 2026-11-27T10:08:03+05:30

- Baseline source commit: `a870d0bd92d9f72de3581f27a433cf19475e9f51`.
- Project target: Java 17.
- Initial runtime: Oracle Java 27, build `27+35-2325` (`java version "27"`, dated 2026-09-15).
- OS: Microsoft Windows 11 Pro, version `10.0.26300`, build `26300`, 64-bit.
- Maven wrapper: Apache Maven 3.10.1.
- Command: `.\mvnw.cmd test`
- Result: PASS, exit code 0; 76 tests run, 0 failures, 0 errors, 0 skipped.
- Maven-reported total time: 11.164 seconds.

## Java 17 verification

Verified: 2026-11-27T10:26:21+05:30

- Runtime: Microsoft OpenJDK 17.0.21.1, build `17.0.21.1+2-LTS`, 64-bit.
- `JAVA_HOME`: `C:\Program Files\Microsoft\jdk-17.0.21.102-hotspot`.
- OS: Microsoft Windows 11 Pro, version `10.0.26300`, build `26300`, 64-bit.
- Maven wrapper: Apache Maven 3.10.1, running on Java 17.0.21.1.
- Command: `.\mvnw.cmd test`
- Result: PASS, exit code 0; 76 tests run, 0 failures, 0 errors, 0 skipped.
- Maven-reported total time: 13.695 seconds.

The test output included expected storage-recovery/corrupt-sidecar warnings; none caused a test failure.

## Standalone Maven cleanup verification

Verified: 2026-11-27T13:12:26+05:30

- Runtime: Microsoft OpenJDK 17.0.21.1, 64-bit.
- OS: Microsoft Windows 11 Pro, version `10.0.26300`, build `26300`, 64-bit.
- `.\mvnw.cmd clean test`: PASS, exit code 0; 75 tests run, 0 failures, 0 errors, 0 skipped.
- `.\mvnw.cmd package`: PASS, exit code 0; 75 tests passed and `target\lsmtree-0.0.1-SNAPSHOT.jar` was created.
