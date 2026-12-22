plugins {
  id("qupath.extension-conventions")
  id("qupath.javafx-conventions")
  `java-library`
}

extra["moduleName"] = "qupath.extension.tilereview"
base {
  archivesName = "qupath-extension-tile-review"
  description = "QuPath extension to review what STAMP preprocessing did to each tile."
}

dependencies {
  implementation(libs.qupath.fxtras)
  implementation(libs.gson)
}
