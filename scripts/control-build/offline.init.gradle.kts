// Gradle takes plugins and libraries from the directory filled by fetch.mjs instead of from the network. What is
// accepted is still decided by gradle/verification-metadata.xml.

// A module's .module file is looked for first: when there is one, the list has no checksum for its .pom.
fun MavenArtifactRepository.useFetched() {
    url = uri("file:///v/fetched/maven")
    metadataSources {
        gradleMetadata()
        mavenPom()
    }
}

beforeSettings { pluginManagement.repositories.maven { useFetched() } }
allprojects { repositories.withType<MavenArtifactRepository>().configureEach { useFetched() } }
