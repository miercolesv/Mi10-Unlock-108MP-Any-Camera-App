#include <dlfcn.h>
#include <stdio.h>
int main(void){
  void *h = dlopen("./camera.test.so", RTLD_NOW);          /* provider: hw_get_module */
  void *hmi = dlsym(h, "HMI");
  void *h2 = dlopen("./camera.test.so", RTLD_NOW);         /* chi override: opens camera.qcom.so by path */
  int (*e)(void) = (int(*)(void)) dlsym(h2, "ChiEntry");
  void *realhmi = dlsym(dlopen("./camera.test.real.so", RTLD_NOW|RTLD_NOLOAD), "HMI");
  printf("HMI from shim handle is shim's: %d\nChiEntry via shim handle: %s -> %d\n", hmi != realhmi, e ? "found" : "MISSING", e ? e() : -1);
  return 0;
}
