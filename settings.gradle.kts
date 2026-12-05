pluginManagement {
    repositories {
        mavenLocal()
        gradlePluginPortal()
        maven(url = "http://nexus.xx/repository/maven-public/") {
            isAllowInsecureProtocol = true
        }
    }
}

dependencyResolutionManagement {
    repositories {
        // mavenLocal ПЕРВЫМ: kdatabase и ksqlite публикуются локально до
        // выхода в Central, и соседние репозитории должны видеть свежую
        // версию сразу. На чистом раннере CI mavenLocal пуст и сразу
        // промахивается — вреда нет.
        mavenLocal()
        // mavenCentral — основной источник на раннере CI.
        mavenCentral()
        maven(url = "http://nexus.xx/repository/maven-public/") {
            isAllowInsecureProtocol = true
        }
    }
}

rootProject.name = "korm"
