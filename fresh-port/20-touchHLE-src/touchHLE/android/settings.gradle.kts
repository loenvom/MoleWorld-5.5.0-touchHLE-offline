/*
 * This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at https://mozilla.org/MPL/2.0/.
 *
 * Parts of this file are derived from SDL 2's Android project template, which
 * has a different license. Please see vendor/SDL/LICENSE.txt for details.
 */
pluginManagement {
    repositories {
        google()
        // GitHub Actions 共享 IP 访问 Maven Central 常被 429 限流，优先走 Google 的官方镜像
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        // GitHub Actions 共享 IP 访问 Maven Central 常被 429 限流，优先走 Google 的官方镜像
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

include(":app")
include(":touchhle")
project(":touchhle").projectDir = file("${rootDir.parentFile}/src")
