# Change log

All notable changes to the project will be documented in this file. This project adheres to [Semantic Versioning](http://semver.org).

## [1.16.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.15.0...launchdarkly-java-sdk-internal-1.16.0) (2026-12-15)


### Features

* Allow eventPersistence in the diagnostic configuration ([#318](https://github.com/launchdarkly/java-core/issues/318)) ([4f7a92e](https://github.com/launchdarkly/java-core/commit/4f7a92e5d9ac39e87a55a4c6a169191f16dc7202))

## [1.15.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.14.1...launchdarkly-java-sdk-internal-1.15.0) (2026-12-03)


### Features

* Count override-affected evaluations separately and send no individual events for them ([#299](https://github.com/launchdarkly/java-core/issues/299)) ([b1c9655](https://github.com/launchdarkly/java-core/commit/b1c96559bc1abffabe6658b9a4490b9948e35acc))

## [1.14.1](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.14.0...launchdarkly-java-sdk-internal-1.14.1) (2026-11-30)


### Bug Fixes

* Accept a payload-transferred event without the deprecated version field ([#279](https://github.com/launchdarkly/java-core/issues/279)) ([319aba1](https://github.com/launchdarkly/java-core/commit/319aba1330644b57787c02ecddae9857ac673df6))

## [1.14.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.13.1...launchdarkly-java-sdk-internal-1.14.0) (2026-11-20)


### Features

* replace permanent event-delivery disable with a bounded cooldown ([#256](https://github.com/launchdarkly/java-core/issues/256)) ([f77bf78](https://github.com/launchdarkly/java-core/commit/f77bf78beab847d0ef116b5e77e5ac15b53531a8))

## [1.13.1](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.13.0...launchdarkly-java-sdk-internal-1.13.1) (2026-11-19)


### Bug Fixes

* Remove java.time.Duration usage from FDv2 goodbye parsing ([#273](https://github.com/launchdarkly/java-core/issues/273)) ([171be16](https://github.com/launchdarkly/java-core/commit/171be16e2cbb97759c7de397b715d50dbbfec654))

## [1.13.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.12.2...launchdarkly-java-sdk-internal-1.13.0) (2026-11-18)


### Features

* Parse protocolFallbackTTL from FDv2 goodbye ([#265](https://github.com/launchdarkly/java-core/issues/265)) ([72d0fe1](https://github.com/launchdarkly/java-core/commit/72d0fe1e6a6477f5ec0ec8e2cf0d75c4a16d469f))


### Bug Fixes

* Clear empty FDv2 selectors in shared protocol handling ([#261](https://github.com/launchdarkly/java-core/issues/261)) ([576b081](https://github.com/launchdarkly/java-core/commit/576b0814c84190b94252cb1b2c82d3a09ce5b8b3))

## [1.12.2](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.12.1...launchdarkly-java-sdk-internal-1.12.2) (2026-09-30)


### Bug Fixes

* Escape attribute names reported in redactedAttributes ([#228](https://github.com/launchdarkly/java-core/issues/228)) ([b1a8f32](https://github.com/launchdarkly/java-core/commit/b1a8f32e57d1cd6e85fbfda98c2a560e208c3149))

## [1.12.1](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.12.0...launchdarkly-java-sdk-internal-1.12.1) (2026-09-28)


### Bug Fixes

* Don't use computeIfAbsent in PerContextEventSummarizer ([#226](https://github.com/launchdarkly/java-core/issues/226)) ([6b02b08](https://github.com/launchdarkly/java-core/commit/6b02b084c438a01de79d9a1b877d4d5d6e806fb2))

## [1.12.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.11.1...launchdarkly-java-sdk-internal-1.12.0) (2026-09-15)


### Features

* **events:** make event serialization usable from another package ([#214](https://github.com/launchdarkly/java-core/issues/214)) ([185dfbb](https://github.com/launchdarkly/java-core/commit/185dfbb776f0d607076baaddeb0ffa6fe4530fff))

## [1.11.1](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.11.0...launchdarkly-java-sdk-internal-1.11.1) (2026-08-28)


### Bug Fixes

* **internal:** narrow TLS classification to certificate failures only ([#206](https://github.com/launchdarkly/java-core/issues/206)) ([e76ff16](https://github.com/launchdarkly/java-core/commit/e76ff1616079caa4446277a4171f5d0cc35dc23f))

## [1.11.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.10.0...launchdarkly-java-sdk-internal-1.11.0) (2026-08-25)


### Features

* **internal:** add FailureClass enum and classifier helpers to HttpErrors (SDK-2789) ([#204](https://github.com/launchdarkly/java-core/issues/204)) ([79766a1](https://github.com/launchdarkly/java-core/commit/79766a1ea917a018ab4a0bb8baf19fb11b77d80a))

## [1.10.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.9.0...launchdarkly-java-sdk-internal-1.10.0) (2026-07-21)


### Features

* Support redacting anonymous context attributes in all events ([#194](https://github.com/launchdarkly/java-core/issues/194)) ([a83a628](https://github.com/launchdarkly/java-core/commit/a83a628b07658b335635afad3a1b36524a91a78f))

## [1.9.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.8.0...launchdarkly-java-sdk-internal-1.9.0) (2026-02-26)


### Features

* commonizes several FDv2 related types ([a14beb9](https://github.com/launchdarkly/java-core/commit/a14beb987e3c9f049c6f81c9771bddce7ba7591d))

## [1.8.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.7.0...launchdarkly-java-sdk-internal-1.8.0) (2026-02-12)


### Features

* Add optional support for per-context summary events. ([#135](https://github.com/launchdarkly/java-core/issues/135)) ([3913d6f](https://github.com/launchdarkly/java-core/commit/3913d6f905b53c5f81bc7d5d044f332343b07182))

## [1.7.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.6.1...launchdarkly-java-sdk-internal-1.7.0) (2026-02-03)


### Features

* Move iterable async queue to internal. ([#125](https://github.com/launchdarkly/java-core/issues/125)) ([971f4b3](https://github.com/launchdarkly/java-core/commit/971f4b357575405afe23cf3441f8835dea45a30e))

## [1.6.1](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.6.0...launchdarkly-java-sdk-internal-1.6.1) (2026-01-13)


### Bug Fixes

* making Selector make public ([#102](https://github.com/launchdarkly/java-core/issues/102)) ([9f4f2ee](https://github.com/launchdarkly/java-core/commit/9f4f2ee89e7a8e8f168ceb7e8a7a4c8ced4f3901))

## [1.6.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.5.1...launchdarkly-java-sdk-internal-1.6.0) (2026-01-13)


### Features

* adds fdv2 payload parsing and protocol handling ([a1412c4](https://github.com/launchdarkly/java-core/commit/a1412c4f217c5c39a8667381ea51e1c758d7c548))

## [1.5.1](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.5.0...launchdarkly-java-sdk-internal-1.5.1) (2025-08-26)


### Bug Fixes

* updating various dependencies to latest minor to incorporate fixes ([b4425d7](https://github.com/launchdarkly/java-core/commit/b4425d74cc5db3c2cba1768b95b1fb903e591684))

## [1.5.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-1.4.0...launchdarkly-java-sdk-internal-1.5.0) (2025-05-21)


### Features

* Enable gzip option for sending events ([#66](https://github.com/launchdarkly/java-core/issues/66)) ([553883d](https://github.com/launchdarkly/java-core/commit/553883df07e60cf65ad3025eff30a9c6ca637262))

## [1.4.0](https://github.com/launchdarkly/java-core/compare/launchdarkly-java-sdk-internal-v1.3.0...launchdarkly-java-sdk-internal-1.4.0) (2025-05-08)


### Features

* Support inline context for custom and migration events ([#55](https://github.com/launchdarkly/java-core/issues/55)) ([7a6a1db](https://github.com/launchdarkly/java-core/commit/7a6a1db5bf1c0643dc19e0998137e9b16f16f7d8))

## [1.3.0] - 2024-03-13
### Changed:
- Redact anonymous attributes within feature events
- Always inline contexts for feature events

## [1.2.1] - 2023-11-14
### Fixed:
- Fixes NPE when interacting with Context created by use of `copyFrom`.  (Thanks, [
pedroafonsodias](https://github.com/launchdarkly/java-sdk-common/pull/15))

## [1.2.0] - 2023-10-11
### Added:
- Added support for the migration operation event.
- Added support for event sampling for feature events and migration operation events.

## [1.1.1] - 2023-06-27
### Changed:
- Bumping Guava version to incorporate CVE fixes.

## [1.1.0] - 2023-03-21
### Added:
- Additional query param related functionality to HttpHelpers

## [1.0.0] - 2022-12-05
Initial release of this project, for use in the upcoming 6.0.0 release of the LaunchDarkly Java SDK and 4.0.0 release of the LaunchDarkly Android SDK.
