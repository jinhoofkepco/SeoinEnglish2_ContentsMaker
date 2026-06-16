// 최상위 빌드 파일 — 서브프로젝트용 플러그인만 등록한다(비즈니스 로직 없음).
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.serialization) apply false
    alias(libs.plugins.compose.compiler) apply false
}
