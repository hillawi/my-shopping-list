# Release builds remove unused code and resources (R8), but keep the original names: the source is
# public, so hiding them gains nothing, and crash logs stay readable without a mapping file.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable
