#ifndef CLONESPACE_IO_REDIRECT_H
#define CLONESPACE_IO_REDIRECT_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

void cs_io_init(int api_level, const char* host_pkg, const char* clone_pkg);
void cs_io_set_native_lib_dir(const char* native_lib_dir);
void cs_io_set_root_enabled(int enabled);
void cs_io_clear_rules(void);
void cs_io_add_redirect_rule(const char* src_prefix, const char* dst_prefix);
int cs_io_get_rule_count(void);
int cs_io_enable_redirect(int hook_loaded_libs);
const char* cs_io_relocate_path(const char* path, char* buf, size_t buf_cap);

#ifdef __cplusplus
}
#endif

#endif // CLONESPACE_IO_REDIRECT_H
