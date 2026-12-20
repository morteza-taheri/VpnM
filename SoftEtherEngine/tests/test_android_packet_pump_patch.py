#!/usr/bin/env python3
from __future__ import annotations
import importlib.util
import pathlib
import unittest
P=pathlib.Path(__file__).resolve().parents[1]/"patches"/"apply_android_packet_pump.py"
S=importlib.util.spec_from_file_location("packet_pump_patch",P)
M=importlib.util.module_from_spec(S); assert S and S.loader; S.loader.exec_module(M)
class PatchTest(unittest.TestCase):
 def test_requires_all_production_anchors(self):
  src='''#include "VLanAndroid.h"
#include "Mayaqua/Tick64.h"
static void VLanAndroidThread(THREAD *thread, void *param) {
 BLOCK *pending = NULL;
 int pending_ofs = 0;
 // DETACH
 FreeBlock(pending);
 // PUMP
 // IPC (hub) -> TUN; a partially written block is kept as the
 // head of the queue and resumed on the next pass
 while (true) { /* source body supplied by upstream patch contract */ }
 // EXIT
 FreeBlock(pending);
}'''
  with self.assertRaises(RuntimeError): M.patch(src)
if __name__=="__main__": unittest.main()
