#ifndef HELLGATE_TRAINER_H
#define HELLGATE_TRAINER_H

#include <stdint.h>

#define TRAINER_TYPE_INT32 0
#define TRAINER_TYPE_FLOAT 1
#define TRAINER_TYPE_AUTO  2   /* unknown scans: each result is an int or a float */

#define TRAINER_CMP_EXACT     0
#define TRAINER_CMP_INCREASED 1
#define TRAINER_CMP_DECREASED 2
#define TRAINER_CMP_CHANGED   3
#define TRAINER_CMP_UNCHANGED 4

#define TRAINER_ERR_NOT_RUNNING (-1)
#define TRAINER_ERR_NO_MEMORY   (-2)
#define TRAINER_ERR_NO_SCAN     (-3)
#define TRAINER_ERR_TOO_BIG     (-4)

#define TRAINER_MAX_LOCKS 32

void     trainer_reset(void);
int64_t  trainer_first_scan(int type, uint32_t target_bits);
int64_t  trainer_unknown_scan(int type);
int64_t  trainer_next_scan(int cmp, uint32_t target_bits);
int      trainer_get_results(uint32_t *vas, uint32_t *vals, int max);
int      trainer_scan_type(void);
int      trainer_read(uint32_t va, uint32_t *out_bits);
int      trainer_write(uint32_t va, uint32_t bits);
int      trainer_lock(int slot, uint32_t va, int type, uint32_t bits);
void     trainer_unlock(int slot);
void     trainer_unlock_all(void);
uint32_t trainer_float_bits(float f);

#endif
