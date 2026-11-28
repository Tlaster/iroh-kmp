use std::sync::Once;

use jni::{
    JNIEnv,
    objects::{JClass, JObject},
};

pub(crate) static INITIALIZED: Once = Once::new();

#[unsafe(no_mangle)]
pub extern "system" fn Java_moe_tlaster_iroh_IrohAndroid_installContext(
    mut env: JNIEnv<'_>,
    _class: JClass<'_>,
    app: JObject<'_>,
) {
    let refs = env
        .get_java_vm()
        .and_then(|vm| Ok((vm, env.new_global_ref(app)?)));
    match refs {
        Ok((vm, app)) => INITIALIZED.call_once(|| {
            // ndk-context stores raw pointers for the process lifetime.
            unsafe {
                iroh::dns::install_android_jni_context(
                    vm.get_java_vm_pointer().cast(),
                    app.as_obj().as_raw().cast(),
                );
            }
            std::mem::forget(app);
        }),
        Err(e) => {
            let _ = env.throw_new("java/lang/IllegalStateException", e.to_string());
        }
    }
}
