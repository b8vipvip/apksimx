from pathlib import Path


def test_apache_httpcore_is_available_to_the_app_classloader():
    build = Path("vendor/upstream-apksim/build.gradle.kts").read_text(encoding="utf-8")
    assert 'runtimeOnly("org.apache.httpcomponents:httpcore:4.4.16")' in build

    # APK bytecode expects the original framework-compatible org.apache.http package names.
    relocate = Path("vendor/upstream-apksim/scripts/relocate-libs.java").read_text(encoding="utf-8")
    assert '"org/apache/http/' not in relocate
