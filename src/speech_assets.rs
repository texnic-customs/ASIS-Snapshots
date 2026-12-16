// Exact, audited entries of the pinned x64 wheel and the two small speech models.
// Each row gives the output name, byte range (start, length), uncompressed size and SHA-256.
type Entry = (&'static str, usize, usize, usize, &'static str);
const DLL: &[Entry] = &[
    ("libgcc_s_seh-1.dll", 2558, 161307, 606425, "201bf8a54ebb490f93ea4beb20740a483bf67036b90b5720f32d0c746a72d1e9"),
    ("libstdc++-6.dll", 163915, 6644277, 26619146, "a1d96a848a567d7657e152cfe92e2fd62da412968cc11ec8bdb04bf20ebc5747"),
    ("libvosk.dll", 6808238, 7058307, 26447872, "9331c2f6a32cf77141af27c9750e79532718f51bbc2e3cea3c60f14ca4251e4e"),
    ("libwinpthread-1.dll", 13866599, 124100, 366907, "92caeb8a4ea281c674003462a233f3b445b685b0a6f93eb11254feda2dda9cde"),
];
const RU: &[Entry] = &[
    ("graph/phones/word_boundary.int", 381, 497, 2166, "23081404fe1cc7338c013a4beec133637147d60472c06ab64ff88ee3d028a7b5"),
    ("graph/Gr.fst", 973, 15032562, 32288259, "189b4f67c69eb34b9d8b47b12f184665e5445667ca5264579b61c6b9eb2cef1e"),
    ("graph/HCLr.fst", 15033632, 6947345, 32993810, "0b096f4676f306aa3e60d2244ef1e24c5c699b8794acf3c3946b59bcc9dca831"),
    ("graph/disambig_tid.int", 21981082, 20, 25, "c3af3dbc5eb301c4b282480d785c04b1642a8db83210a12332e9790e50146fd2"),
    ("am/final.mdl", 21981283, 14549370, 15862383, "36d67b53dc90d96ea48097f9e17e7c5937689ad76cb8bed25091317bbaf25919"),
    ("README", 36530742, 309, 660, "b662517cacda14945e159538d6dd8faff23bd706e024c4fb338b6013c9939b9e"),
    ("conf/model.conf", 36531237, 154, 289, "dd7178da0e99fdbe489816c1e9702c3daa28e02accacc2993e0becb7af33b80c"),
    ("conf/mfcc.conf", 36531488, 95, 131, "1e2228006d01d805ad1c267fee9f79709ca87ac51bd82b0e3f5c69ba543f0fc4"),
    ("ivector/final.dubm", 36531775, 154161, 168048, "7dffe22bd992d7274fba925632bded4756d82dfd9b962d3c703110251fdf35b8"),
    ("ivector/global_cmvn.stats", 36686044, 450, 1077, "c600cbf4acfbfac99d587040d48dc31129cd635b112ff15bfa2e9d3b0cece1f8"),
    ("ivector/final.ie", 36686593, 9504683, 9927287, "94f2558d00fe199ac01409281352eb16707ec075baaf9cc0d7b53011583cfa0e"),
    ("ivector/final.mat", 46191376, 42855, 44975, "956577d396b636fe359b4321f10df5ed6a76bdfdec366b4a2b7d3242e524f04f"),
    ("ivector/splice.conf", 46234333, 27, 35, "9f0c5f7c82d18eaf25d8bce470efa9f7741f88411fe428774bc0a9bb69a24756"),
    ("ivector/online_cmvn.conf", 46234467, 82, 95, "a2f3571754b64297cb7efb2e7ca3df61995c5a45fcbb97188f90613552bb2dfe"),
];
const EN: &[Entry] = &[
    ("am/final.mdl", 273, 14633582, 15962575, "75370a0137f9daf8f469dedd7daa4513ae7a621f03240c6e512e2b50b656a7b6"),
    ("graph/disambig_tid.int", 14634055, 44, 102, "9ad87cc166d0998f08f758f47a6223a120dfffcbee805c4849c3aa5e6bb3c0fc"),
    ("graph/HCLr.fst", 14634199, 4751510, 22416994, "5caafba3081e1646545ac6bff0dd7a318e53dcbdc86f237909ce1d2ac1293d34"),
    ("graph/Gr.fst", 19385807, 13684365, 24013795, "023c8b7e30704a9e37765c635c252e608a02f361235bf94abdcf2a5225d85b20"),
    ("graph/phones/word_boundary.int", 33070387, 415, 1761, "da199d9c991e0e84681ddbb34627b915b26302d50a8fdaa23c51e2bc3a50b5c3"),
    ("conf/model.conf", 33070994, 153, 290, "8f14cb1eeb07c762c371db648c6be688d347236155ca0f64fb13b6567a8ce81f"),
    ("conf/mfcc.conf", 33071247, 95, 131, "1e2228006d01d805ad1c267fee9f79709ca87ac51bd82b0e3f5c69ba543f0fc4"),
    ("ivector/splice.conf", 33071541, 27, 35, "9f0c5f7c82d18eaf25d8bce470efa9f7741f88411fe428774bc0a9bb69a24756"),
    ("ivector/final.dubm", 33071672, 153941, 168048, "8c5d7dd69d2122313baaf19f61f35dd3fa18b70c62ac0687e311e1c46e6daca7"),
    ("ivector/global_cmvn.stats", 33225724, 454, 1080, "33be09afcc80059847a275c3d043b51f1ab954c7c2438ddbbf4745e8ba144ff9"),
    ("ivector/final.ie", 33226280, 7933906, 8288887, "3f37faf90c375b9e4740b569398b5829ed9cc07d19be6d441f72c3b71d7efcc6"),
    ("ivector/online_cmvn.conf", 41160296, 82, 95, "a2f3571754b64297cb7efb2e7ca3df61995c5a45fcbb97188f90613552bb2dfe"),
    ("ivector/final.mat", 41160481, 42933, 44975, "ddd83586dc5f928cda8738b922c85ffe38fc789cb5f9151a712ca12f37265382"),
    ("README", 41203506, 164, 199, "c0cf286e4f7783306c5f6469b37db69228fb16803b03cae661edb2d7bba64ebb"),
];
