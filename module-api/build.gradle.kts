plugins { alias(libs.plugins.agp.lib) }

android {
    namespace = "org.commposed.api"
    androidResources { enable = false }
    defaultConfig { consumerProguardFiles("consumer-rules.pro") }
}
