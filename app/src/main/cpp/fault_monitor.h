#ifndef CLONESPACE_FAULT_MONITOR_H
#define CLONESPACE_FAULT_MONITOR_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

void cs_fault_init(const char* crash_log_path, const char* proc_label, const char* clone_pkg);
void cs_fault_set_clone(const char* clone_pkg);
void cs_fault_record_io_error(const char* op, const char* path, int err_no);
size_t cs_fault_drain(char* out_buf, size_t cap);

#ifdef __cplusplus
}
#endif

#endif // CLONESPACE_FAULT_MONITOR_H
