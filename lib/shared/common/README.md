# LaunchDarkly SDK Java Common Code

[![Circle CI](https://circleci.com/gh/launchdarkly/java-sdk-common.svg?style=shield)](https://circleci.com/gh/launchdarkly/java-sdk-common)
[![Javadocs](http://javadoc.io/badge/com.launchdarkly/launchdarkly-java-sdk-common.svg)](http://javadoc.io/doc/com.launchdarkly/launchdarkly-java-sdk-common)

This project contains Java classes and interfaces that are shared between the LaunchDarkly server-side Java SDK and the LaunchDarkly Android SDK. Code that is specific to one or the other is in [java-server-sdk](https://github.com/launchdarkly/java-server-sdk) or [android-client-sdk](https://github.com/launchdarkly/android-client-sdk).

## Supported Java versions

While this version of the library requires Java 8 or later, you should use the latest patched version of a supported Java release.

## Contributing

See [Contributing](CONTRIBUTING.md).

## About LaunchDarkly
 
* LaunchDarkly is a continuous delivery platform that provides feature flags as a service and allows developers to iterate quickly and safely. We allow you to easily flag your features and manage them from the LaunchDarkly dashboard.  With LaunchDarkly, you can:
    * Roll out a new feature to a subset of your users (like a group of users who opt-in to a beta tester group), gathering feedback and bug reports from real-world use cases.
    * Gradually roll out a feature to an increasing percentage of users, and track the effect that the feature has on key metrics (for instance, how likely is a user to complete a purchase if they have feature A versus feature B?).
    * Turn off a feature that you realize is causing performance problems in production, without needing to re-deploy, or even restart the application with a changed configuration file.
    * Grant access to certain features based on user attributes, like payment plan (eg: users on the ‘gold’ plan get access to more features than users in the ‘silver’ plan). Disable parts of your application to facilitate maintenance, without taking everything offline.
* LaunchDarkly provides feature flag SDKs for a wide variety of languages and technologies. Read [our documentation](https://launchdarkly.com/docs/sdk?utm_source=github&utm_medium=sdk_readme&utm_campaign=devrel&utm_term=java_sdk&utm_content=java_core_readme) for a complete list.
* Explore LaunchDarkly
    * [launchdarkly.com](https://launchdarkly.com/?utm_source=github&utm_medium=sdk_readme&utm_campaign=devrel&utm_term=java_sdk&utm_content=java_core_readme "LaunchDarkly Main Website") for more information
    * [docs.launchdarkly.com](https://launchdarkly.com/docs/home?utm_source=github&utm_medium=sdk_readme&utm_campaign=devrel&utm_term=java_sdk&utm_content=java_core_readme  "LaunchDarkly Documentation") for our documentation and SDK reference guides
    * [apidocs.launchdarkly.com](https://apidocs.launchdarkly.com/  "LaunchDarkly API Documentation") for our API documentation
    * [blog.launchdarkly.com](https://launchdarkly.com/blog?utm_source=github&utm_medium=sdk_readme&utm_campaign=devrel&utm_term=java_sdk&utm_content=java_core_readme  "LaunchDarkly Blog Documentation") for the latest product updates
