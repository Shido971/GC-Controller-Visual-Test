#ifndef GTS_COMPAT_SI_H
#define GTS_COMPAT_SI_H
#include "ogc_compat.h"
/* SI_SetXY(lines, polls): the console polls the controller `polls` times per video frame and calls
   the sampling callback after each poll. pad_pc.c replays that rhythm (see poll_thread). */
void vct_pad_set_polls_per_frame(int cnt);
static inline u32 SI_SetXY(u16 line, u8 cnt) { (void)line; vct_pad_set_polls_per_frame(cnt); return 1; }
#endif
