# Changelog

This file records notable changes to FlowKit. It follows
[Keep a Changelog 2.0.0](https://keepachangelog.com/en/2.0.0/) and
[Semantic Versioning](https://semver.org/spec/v2.0.0.html).

See [GitHub Releases](https://github.com/huahill/flow-kit/releases) for earlier VAdmin versions.

## [Unreleased]

## [0.7.0] - 2026-12-30

### Changed

- **Breaking:** VAdmin is now FlowKit. Replace `vadmin-bom` and
  `vadmin-spring-boot-starter` with `flowkit-bom` and
  `flowkit-admin-spring-boot-starter` for the administration console.
  Update imports to the `io.huahill.flowkit` package hierarchy.

### Fixed

- Redis session failover preserves forwarded responses on Tomcat 11 and
  covers authentication endpoints in the administration scope.
- Active Vaadin requests refresh the UI heartbeat. Session decoding failures
  for the current version are now logged.

### Added

- Standalone Vaadin applications can use `flowkit-runtime-spring-boot-starter`
  without installing the administration shell or its persistence dependencies.
- Applications can opt into fenced Redis session failover and isolate
  administration and standalone sessions on the same origin.

## [0.6.1] - 2026-12-22

This release uses the VAdmin artifact names.

### Changed

- The VAdmin BOM aligns applications with Vaadin 25.4.0.

### Fixed

- The administration page frame no longer adds a second scrollbar.
- The Docker build includes the atomic operations library required by Node.js
  during the Vaadin frontend build.

[Unreleased]: https://github.com/huahill/flow-kit/compare/v0.7.0...main
[0.7.0]: https://github.com/huahill/flow-kit/compare/v0.6.1...v0.7.0
[0.6.1]: https://github.com/huahill/flow-kit/compare/v0.6.0...v0.6.1
