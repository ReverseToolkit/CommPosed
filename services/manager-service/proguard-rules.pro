# ParcelableListSlice writes each element's class name. Both processes must retain this name,
# unlike typed AIDL parcelables whose CREATOR is supplied by the receiver.
-keep class org.commposed.ipc.ZipModuleInfo { *; }
