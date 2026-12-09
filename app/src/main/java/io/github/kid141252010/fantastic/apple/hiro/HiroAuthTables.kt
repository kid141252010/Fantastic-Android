// SPDX-License-Identifier: AGPL-3.0-only
// Adapted from Hiro d2c8a1ac40df9522bea47c8dadd5cf040bdd86cf, hiro/auth/.
// Modified 2026-12-09: Android/store-only pure Kotlin port; no Python runtime.
package io.github.kid141252010.fantastic.apple.hiro

// Generated losslessly from tables_gen.py and store_tables.py at the pinned commit.
internal object HiroAuthTables {
    // adi/data/tables.hpp:arithmetic_hash_initial_state
    val arithmeticInitial = intArrayOf(-1501207076, -948796888, 1863161121, -911879930, -1129762659, -543448661, 1381173525, 1853166609)
    // adi/data/tables.hpp:arithmetic_hash_round_constants
    val arithmeticRounds = intArrayOf(568070428, -1217636415, 820458248, -2043979883, 2002361524, -1069882333, 1456847006, 677829154, -1652798466, 832963941, 584386648, 1476832398, -326386675, -1315878556, 2095888522, -1945617735, -804913361, 1142472797, -1241419820, 358600795, 1657663222, -941219252, -1289077825, 2084127257, 835874217, 1713438659, -322394171, 1096142072, -291842858, -569708636, 2060468650, -7841527, -1222028705, -1590121867, 308171181, -1992084841, -521673297, 1358870090, -32358776, -739091705, -1888122000, -1321860504, 723035419, 2111714031, 2086226130, 462939453, 437288599, 1527464131, 284917476, -1113376609, 1328377086, -567138900, -1554975300, 1489585851, -190201356, 170057509, -107200581, -1277296408, 226357377, 999000258, 1796002849, 1148400731, 210183908, 1299151292)
    // adi/data/tables.hpp:encoded_key_offsets
    val encodedOffsets = HiroCrypto.unhex("b59b72dc2cc492e9d8be008de43d19c1")
    // adi/data/tables.hpp:decoded_key_offsets
    val decodedOffsets = HiroCrypto.unhex("00000000000000000000000000000000")
    // adi/parameters.cpp:end_data
    val end = HiroCrypto.unhex("5b9c0d2343a4f2a1a128e10d95faa90adc8eb099f5e55f7c317d1dbf37c7016a0043bd070143fafb650208a8e56ae98715ba1b1302ba1ba8e56ae9871519808715ba1ba8e56ae91d206ae98715ba1ba8e52240e98715ba1ba8e56a240115ba1ba8e56ae9872d041ba8e56ae98715ba3410e56ae98715ba1ba800b5edd2cd7a7593a51108a9a8540e77711b5f18045fa9a8540e77711b1c20540e77711b5fa9a82110a8540e77711b5fa923400e77711b5fa9a854298077711b5fa9a8540e32021b5fa9a8540e77713c01711b5fa9a8540e770079fd38da80415876041052d4de10ebc13cf507043cf552d4de10ebc10f08f552d4de10ebc13c1402c13cf552d4de10eb1e01ebc13cf552d4de10258010ebc13cf552d4de2640de10ebc13cf552d42c20d4de10ebc13cf552006901ca4277f7812b0501dba587582c88c6cf0b80cfdba587582c88c60e08582c88c6cfdba5871502a587582c88c6cfdb1a40c6cfdba587582c88332088c6cfdba587582c38102c88c6cfdba587583d0487582c88c6cfdba515ba1ba8e56ae987711b5fa9a8540e77ebc13cf552d4de10dba587582c88c6cf127ad36fe41f7e8ab8b198e3e6847349760e1208f779d9c972e428672a6c5fc30f8b9fa4fbc469db6773a9f10813d7aceb95f4c657f2fc44b66c982b8995bea06910ec563ef5ff075898c2d515227b4ce98230287b313d377ec80d7614f0a9c3518a870035bd7b348382ca0fd71c80ab8012e451986215ef02c091b38d9cbe133751ebf62641b44c0f9382b7a0a8cb1c907d28842b9f967c9a1d4f81f548eacf7221b81d4711f41708c8c1e33567cd00a891a527c98c3a870ffec1320038b205a9df0e39f09b4b08b2bc6a86a2c0e15687fd495171c65b9a871ee16561d68bb832fd8fd54681b8b0af03436181dafc13")
    // adi/parameters.cpp:request_data
    val request = HiroCrypto.unhex("e3cb8696dcd69240310091ae69ed2ac25c022d990dfaacbea694e44d35c331872448637c31d38c499b5b4dc7d3ffa7e3139f71c093e90d9af193571c29648bf181e514eb47e8a5df35713a00434135d782b24e404ac8e82eaa8ffb5286f4a7a9b28145514f5d0b3a3980ee04a35a65753da3564b0a8aa965dfbe5d691dc4a2991f10a42856b4d669d8702013388350e2a46dea0e8d03042d27d08f057e4bf269571b9c5d829290293d712360e834bdfc3a0ba53e660a511cdfd4d024b93a38bc921c7dda19a749a8fb83c76ef8788529b367d998b9e82a37f72be12ba934c43478ae51f283dd4250d01b79292df3aeb6dd4146c4c397d40372ab7fef32a55b7215390c95fb56b554e8f5cca1d09e82e9a8a22e001adbccdbd39c58a05d4bf4b76d4495bd23aa1de7464a956241a716907438280c194f6b8f0baae342da01d97d5b9c0d2343a4f2a1a128e10d95faa90adc8eb099f5e55f7c317d1dbf37c7016a0043bd070143fafb650208a8e56ae98715ba1b1302ba1ba8e56ae9871519808715ba1ba8e56ae91d206ae98715ba1ba8e52240e98715ba1ba8e56a240115ba1ba8e56ae9872d041ba8e56ae98715ba3410e56ae98715ba1ba800b5edd2cd7a7593a51108a9a8540e77711b5f18045fa9a8540e77711b1c20540e77711b5fa9a82110a8540e77711b5fa923400e77711b5fa9a854298077711b5fa9a8540e32021b5fa9a8540e77713c01711b5fa9a8540e770079fd38da80415876041052d4de10ebc13cf507043cf552d4de10ebc10f08f552d4de10ebc13c1402c13cf552d4de10eb1e01ebc13cf552d4de10258010ebc13cf552d4de2640de10ebc13cf552d42c20d4de10ebc13cf552006901ca4277f7812b0501dba587582c88c6cf0b80cfdba587582c88c60e08582c88c6cfdba5871502a587582c88c6cfdb1a40c6cfdba587582c88332088c6cfdba587582c38102c88c6cfdba587583d0487582c88c6cfdba515ba1ba8e56ae987711b5fa9a8540e77ebc13cf552d4de10dba587582c88c6cf127ad36fe41f7e8ab8b198e3e6847349760e1208f779d9c972e428672a6c5fc30f8b9fa4fbc469db6773a9f10813d7aceb95f4c657f2fc44b66c982b8995bea06910ec563ef5ff075898c2d515227b4ce98230287b313d377ec80d7614f0a9c3518a870035bd7b348382ca0fd71c80ab8012e451986215ef02c091b38d9cbe133751ebf62641b44c0f9382b7a0a8cb1c907d28842b9f967c9a1d4f81f548eacf7221b81d4711f41708c8c1e33567cd00a891a527c98c3a870ffec1320038b205a9df0e39f09b4b08b2bc6a86a2c0e1563795020c05f77009cbfeaa78a5bcb3175bad60b9deaaaa8d15d665c629357ea0a16e56fcb8c4523b4430938f67d8444cb52ce20a2bddf27e5e5b8be3a3a00a915632d1f3bfd30fa5")
    // adi/parameters.cpp:state_data
    val state = HiroCrypto.unhex("9e3f640541418ec49b60c0ceaf779dfe622033652038640a303036346366302000000000000000000000000000000000008a443fbb0994a6e5b681dbdfc0b16830392033342038372035652063332035320a303062be39128f72b01ce3cb8696dcd69240310091ae69ed2ac25c022d990dfaacbea694e44d35c331877c30b79340835fb9cb28281ae5f23dc422422d54d3fdbf20e7c47ec9ffa960d1050505050505050505050505050505050102040810204080010204081020408001020408102040800102040810204080050d7a386e7c0317ceb40c8964abcd20243ba327a9c728709d6d841288c8b098a70126671c0f108239bfbc14afa1459c2435bad3bfa7bbe3bbcd6498a6a075cf4ca582680d7efa1a")
    // adi/parameters.cpp:store_data
    val store = HiroCrypto.unhex("b43501b1d226eb95621897b02ebd69cca304b22662115ce0c8412c4442306c462962e35e2962e35e2962e35e2962e35e851f0b0dbee0a661f52f2427140fcc77135e223a70dbd6c75b017714440ca2ce")
    // adi/provisioning/mixer.cpp:working_base
    val workingMixer = HiroCrypto.unhex("c9e816954d702c67b80728695e1ceceb6220e3161094ba04cab40039adedbb2ce81aeafde157416800ed8d826b843069de7d31fa4b1325c54d177ad2975c81dc")
    // adi/provisioning/seed.cpp:working_base
    val workingSeed = HiroCrypto.unhex("d2d17cdc807700a85456593d31219ee5199ed1bb1ca1e615dc4c00d9889cfc9d1abad564c439bbfa00a133acf9fdc521a2808d9adcd603e1c66d8c02f2a7e5b6")
    // sap/data/aes.hpp:aes_sbox
    val sbox = HiroCrypto.unhex("637c777bf26b6fc53001672bfed7ab76ca82c97dfa5947f0add4a2af9ca472c0b7fd9326363ff7cc34a5e5f171d8311504c723c31896059a071280e2eb27b27509832c1a1b6e5aa0523bd6b329e32f8453d100ed20fcb15b6acbbe394a4c58cfd0efaafb434d338545f9027f503c9fa851a3408f929d38f5bcb6da2110fff3d2cd0c13ec5f974417c4a77e3d645d197360814fdc222a908846eeb814de5e0bdbe0323a0a4906245cc2d3ac629195e479e7c8376d8dd54ea96c56f4ea657aae08ba78252e1ca6b4c6e8dd741f4bbd8b8a703eb5664803f60e613557b986c11d9ee1f8981169d98e949b1e87e9ce5528df8ca1890dbfe6426841992d0fb054bb16")
    // sap/data/aes.hpp:aes_inverse_sbox
    val inverseSbox = HiroCrypto.unhex("52096ad53036a538bf40a39e81f3d7fb7ce339829b2fff87348e4344c4dee9cb547b9432a6c2233dee4c950b42fac34e082ea16628d924b2765ba2496d8bd12572f8f66486689816d4a45ccc5d65b6926c704850fdedb9da5e154657a78d9d8490d8ab008cbcd30af7e45805b8b34506d02c1e8fca3f0f02c1afbd0301138a6b3a9111414f67dcea97f2cfcef0b4e67396ac7422e7ad3585e2f937e81c75df6e47f11a711d29c5896fb7620eaa18be1bfc563e4bc6d279209adbc0fe78cd5af41fdda8338807c731b11210592780ec5f60517fa919b54a0d2de57a9f93c99cefa0e03b4dae2af5b0c8ebbb3c83539961172b047eba77d626e169146355210c7d")
    // sap/data/keys.hpp:initial_key_stream_state
    val streamInitial = intArrayOf(-1280839071, 1242292121, -184141447, 817951379)
    // sap/data/keys.hpp:key_material_mask
    val materialMask = HiroCrypto.unhex("cf983b55b7be6f56360952d45a9c35a5")
    // sap/data/keys.hpp:key_stream_coefficients
    val streamCoefficients = intArrayOf(318050783, -1023488053, 1979063045, 1985225001)
    // sap/data/session.hpp:decoder_constants
    val decoder = HiroCrypto.unhex("cf983b55b7be6f56360952d45a9c35a50ccf73dd2564d2e42b2eac989e831bff0ccf73dd2564d2e42b2eac989e831bffdb150d4d86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af32d2241886fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af3b68509a86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af05a458a386fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2afc6d5e4fc86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af5729cecb86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2afa31838ce86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2afa746b9ec86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af86fae76d0b9ed2af1694563b5819dc7c7f4cc68fa637cb82603698a37332f7575467eda48d1ce0a94b1db3883372b7171427ade4cd5ca0e90b5df3c86627e2424172f8b19809f5bc5e08a69dafee2b8b88bb317851c03c7597c16f544809cc6c6f5cd69fb627db92702688b36322e7474477fdb49d0cf0b95b0da3981554913132018bc2eb7a86cf2d7bd5ee0140852526159fd6ff6e92db396fc1fa6524e1414271fbb29b0af6bf5d0ba59e1253963635068cc5ec7d81c82a7cd2e96c2de8484b78f2bb9203ffb65402ac97f2b376d6d5e66c250c9d6128ca9c32093c7db8181b28a2ebc253afe60452fcc7f7b673d3d0e369200998642dcf99370c0445802023109ad3fa6b97de3c6ac4fff7b673d3d0e369200998642dcf99370c9fde1bbbb88b014861f00c45a7f15f64d39257f7f4c74d042dbc4009ebbd13284908cd6d6e5dd79eb726da93712789b24e0fca6a695ad099b021dd9476208eb5c18045e5e6d55f163fae521bf9af013aa6e7228281b2387158c9357c9ec8665d4a0bce6e6d5ed49db425d99072248ab15918dd7d7e4dc78ea736ca83613799a2b2f3369695a62c654cdd21688adc7249a2e3268685b63c755ccd31789acc62593071b4141724aee7ce5fa3ea085ef0cbbdfc39999aa9236a43d22e6785d37d4698d91cbcbf8c064f66f70b42a0f658634302c7676457dd94bd2cd0997b2d83b82263a6060536bcf5dc4db1f81a4ce2d96928ed4d4e7df7be9706fab35107a9925617d2727142c881a839c58c6e3896adfbba7fdfdcef652c05946821c3953b007130f5555665efa68f1ee2ab491fb18a3170b5151625afe6cf5ea2eb095ff1ca81c005a5a6951f567fee125bb9ef417a4b0acf6f6c5fd59cb524d89173258bb02d6ca9090a39b3fad342bef71543edd67e3ffa5a596ae0a98011eda44610be852564a1010231bbf2db4ab6ff1d4be5deffbe7bdbd8eb612801906c25c7913f040b4a8f2f2c1f95dcf56498d13365cbf0d59451f1f2c14b022bba460fedbb152eabea2f8f8cbf357c55c4387193c56b50aaeb2e8e8dbe347d54c5397092c46a513f7ebb1b182ba1e8c150ace50751ffc4f2b376d6d5e66c250c9d6128ca9c320984c500a0a3901a537aeb175ebcea447f0a4b8e2e2d1e94ddf46599d03264caf187c603a3a093195079e8145dbfe9477cd59451f1f2c14b022bba460fedbb152e1352973734078dc4ed7c80c92b7dd3e85716d3737043c980a938c48d6f3997acbcfd38989ba8226b42d32f6684d27c47bdfc39999aa9236a43d22e6785d37d462061a4040734bef7de4fb3fa184ee0dbbeff3a9a99aa206940d12d6486d07e45a1e0258586b53f765fce327b99cf615a7e3ffa5a596ae0a98011eda44610be859ddc19b9ba89034a63f20e47a5f35d660243862625169cd5fc6d91d83a6cc2f988c90cacaf9c165f76e71b52b0e648732362a7070437bdf4dd4cb0f91b4de3d8b6f7329291a2286148d9256c8ed8764d19589d3d3e0d87cee7768ac32177d9e23170b5151625afe6cf5ea2eb095ff1cae0a164c4c7f47e371e8f733ad88e201bb3f2379794a72d644ddc20698bdd73485819dc7c7f4cc68fa637cb82603698a39bda1fbfbc8f054c65f40841a3f55b604b0acf6f6c5fd59cb524d89173258bb085c401a1a2911b527bea165fbdeb457ef0b174d4d7e46e270e9f632ac89e300b2c6da8080b38b2fbd243bff61442ecd72362a7070437bdf4dd4cb0f91b4de3d80e4f8a2a291a90d9f0619dd43660cef5e4a560c0c3f07a331a8b773edc8a241fb2f3369695a62c654cdd21688adc7249c28346e6e5d65c153cad5118faac0239ca8b4eeeedde541d34a55910f2a40a316e2fea4a497af0b99001fdb45600ae956829ec4c4f7cf6bf9607fbb25006a8933475b0101320aae3ca5ba7ee0c5af4cf6f2eeb4b487bf1b89100fcb55701af942061a4040734bef7de4fb3fa184ee0dbe5a461c1c2f17b321b8a763fdd8b251e6928ed4d4e7df7be9706fab35107a992fcbd78d8dbe8622b02936f26c4923c07c68742e2e1d2581138a9551cfea8063ddf9e5bfbf8cb410821b04c05e7b11f245c1dd8787b48c28ba233cf8664329ca7e4a560c0c3f07a331a8b773edc8a241f3475b0101320aae3ca5ba7ee0c5af4cf7b3aff5f5c6fe5ac8514e8a14315bb805d1cd9797a49c38aa332ce8765339da6db9a5ffffccf450c25b44801e3b51b20a7e6238380b3397059c8347d9fc9675c4706c3636053d990b928d49d7f2987bc7f3efb5b586be1a88110eca54711bf84a2e3268685b63c755ccd31789acc625991d015b5b6850f466ffe024ba9ff516ab4f5309093a02a634adb276e8cda744f0041842427149ed7fe6f93da386ec0fb4809cc6c6f5cd69fb627db92702688b34100c5656655df96bf2ed29b792f81ba7d3cf9595a69e3aa8312eea74513bd864a0bce6e6d5ed49db425d99072248ab1bafb3e9e9dae246d44d5296082d47a416322e7474477fdb49d0cf0b95b0da3981051943437048ec7ee7f83ca287ed0eb4203c6666556dc95bc2dd1987a2c82b9a9e82d8d8ebd377e57c63a7391c76952ffbe7bdbd8eb612801906c25c7913f045f1edb7b784bc188a130cc8567319fa42b6aaf0f0c3fb5fcd544b8f11345ebd01d5c99393a0983cae3728ec72573dde67839fc5c5f6ce6af8617eba24016b883fdbc79d9dae9632a03926e27c5933d063d7cb9191a29a3eac352aee70553fdc64302c7676457dd94bd2cd0997b2d83b82f6eab0b083bb1f8d140bcf51741efd496d712b2b182084168f9054caef8566d6120e5454675ffb69f0ef2bb590fa19aefae6bcbc8fb713811807c35d7812f145a1bde7e7d4ec48da435c98062349aa190d114b4b7840e476eff034aa8fe506b3c7db8181b28a2ebc253afe60452fcc77938fd5d5e6de7ae8716eaa34117b982fcbd78d8dbe8622b02936f26c4923c07f3b277d7d4e76d240d9c6029cb9d33080140852526159fd6ff6e92db396fc1fa7233f6565566eca58c1de1a84a1cb28992d316b6b5860c456cfd0148aafc526918599c3c3f0c86cfe6778bc22076d8e32a6bae0e0d3eb4fdd445b9f01244ead12766a3030033b9f0d948b4fd1f49e7dcabea2f8f8cbf357c55c4387193c56b5098d91cbcbf8c064f66f70b42a0f658635d1cd9797a49c38aa332ce8765339da6de9f5afaf9ca400920b14d04e6b01e25e7a663c3c0f379301988743ddf89271c1e5f9a3a390a80c9e0718dc42670dee5")
    // sap/data/session.hpp:payload_padding
    val padding = HiroCrypto.unhex("72c4300a3ee81cae1a8cf8")
    // sap/mac_key.hpp:divisors
    val divisors = HiroCrypto.unhex("071b2f4d091d314f05192d4b")
    // sap/mac_key.hpp:offsets
    val offsets = intArrayOf(256, 48, 160, 128, 80, 0, 192, 448)
    // sap/mac_key.hpp:outputs
    val outputs = intArrayOf(512, 448, 192, 0, 80, 128, 160, 48, 256)
    // sap/mac_key.hpp:pairs
    val pairs = HiroCrypto.unhex("04000b0e")
    // sap/mac_key.hpp:permutation
    val permutation = HiroCrypto.unhex("0106030800040b0e020d09050a0f0c07")
    // sap/mac_key.hpp:rcon
    val rcon = HiroCrypto.unhex("0001020408102040801b36")
    // sap/mac_key.hpp:rows
    val rows = HiroCrypto.unhex("01000203")
    // sap/mac_key.hpp:sources
    val sources = intArrayOf(544, 260, 296, 156, 548, 264, 300, 400, 552, 268, 32, 404, 556, 128, 36, 408, 272, 132, 40, 412, 276, 136, 44, 560, 280, 140, 144, 564, 284, 288, 148, 568, 256, 292, 152, 572)
    // sap/mac_key.hpp:sources#2
    val pairSources = intArrayOf(160, 512, 96, 0, 448, 304, 480, 368, 336)
    // sap/mac_key.hpp:widths
    val widths = HiroCrypto.unhex("03030501")
    // sap/session_blob.hpp:pattern
    val pattern = HiroCrypto.unhex("abcdef")
    val storeCodecs = listOf(
        HiroMatrixCodec(22, HiroCrypto.unhex("7d19726c8dd349c4"), listOf(
            HiroMatrixColumn(17, 222, HiroCrypto.unhex("3be0565d5be2b17c")),
            HiroMatrixColumn(19, 94, HiroCrypto.unhex("976b68fde9ac1bbf")),
            HiroMatrixColumn(28, 131, HiroCrypto.unhex("04ddabebbb4a8b17")),
            HiroMatrixColumn(54, 42, HiroCrypto.unhex("eb6ac441c644d75a")),
            HiroMatrixColumn(58, 126, HiroCrypto.unhex("7d4d9828d888fa4b")),
            HiroMatrixColumn(60, 146, HiroCrypto.unhex("1077aeafee292e5c")),
            HiroMatrixColumn(61, 28, HiroCrypto.unhex("671ccaab6b5c368f")),
            HiroMatrixColumn(63, 252, HiroCrypto.unhex("5eada1f7a7b26cfe"))
        )),
        HiroMatrixCodec(59, HiroCrypto.unhex("4dd80248472dc497"), listOf(
            HiroMatrixColumn(12, 153, HiroCrypto.unhex("20ee5d5fdd525cb8")),
            HiroMatrixColumn(13, 227, HiroCrypto.unhex("9d702baead71d83e")),
            HiroMatrixColumn(32, 53, HiroCrypto.unhex("08bb57d77794172e")),
            HiroMatrixColumn(37, 140, HiroCrypto.unhex("b30e65d5b52e1bc7")),
            HiroMatrixColumn(39, 98, HiroCrypto.unhex("5eada1f7a7b26cfe")),
            HiroMatrixColumn(41, 89, HiroCrypto.unhex("ec8359756d8bc6f1")),
            HiroMatrixColumn(52, 190, HiroCrypto.unhex("0177eafaee92e2c5")),
            HiroMatrixColumn(62, 221, HiroCrypto.unhex("eb6ac441c644d75a"))
        )),
        HiroMatrixCodec(43, HiroCrypto.unhex("448489532e7ef056"), listOf(
            HiroMatrixColumn(8, 85, HiroCrypto.unhex("08bb57d77794172e")),
            HiroMatrixColumn(10, 255, HiroCrypto.unhex("bea64c146c447da5")),
            HiroMatrixColumn(15, 192, HiroCrypto.unhex("2fd6d0fbd359367f")),
            HiroMatrixColumn(18, 73, HiroCrypto.unhex("fa9a3150b111f596")),
            HiroMatrixColumn(22, 211, HiroCrypto.unhex("f53562a06322eb2d")),
            HiroMatrixColumn(33, 116, HiroCrypto.unhex("ce389557d6b86c1f")),
            HiroMatrixColumn(34, 131, HiroCrypto.unhex("d7d489828d88afb4")),
            HiroMatrixColumn(47, 3, HiroCrypto.unhex("5eada1f7a7b26cfe"))
        )),
        HiroMatrixCodec(74, HiroCrypto.unhex("9e68a61015baadc3"), listOf(
            HiroMatrixColumn(5, 190, HiroCrypto.unhex("3be0565d5be2b17c")),
            HiroMatrixColumn(24, 195, HiroCrypto.unhex("1077aeafee292e5c")),
            HiroMatrixColumn(27, 219, HiroCrypto.unhex("79b686df9ecab1fb")),
            HiroMatrixColumn(30, 169, HiroCrypto.unhex("f53562a06322eb2d")),
            HiroMatrixColumn(31, 254, HiroCrypto.unhex("cbb534fef4568ddf")),
            HiroMatrixColumn(36, 185, HiroCrypto.unhex("04ddabebbb4a8b17")),
            HiroMatrixColumn(46, 201, HiroCrypto.unhex("d7d489828d88afb4")),
            HiroMatrixColumn(55, 30, HiroCrypto.unhex("5eada1f7a7b26cfe"))
        )),
        HiroMatrixCodec(0, HiroCrypto.unhex("380824d12cb4162a"), listOf(
            HiroMatrixColumn(1, 64, HiroCrypto.unhex("b2ea42a0fab13c2a")),
            HiroMatrixColumn(4, 1, HiroCrypto.unhex("0102040810204080")),
            HiroMatrixColumn(6, 32, HiroCrypto.unhex("2ebb1bf91ad505f3")),
            HiroMatrixColumn(26, 2, HiroCrypto.unhex("e4b4c133cdd5d2ee")),
            HiroMatrixColumn(40, 16, HiroCrypto.unhex("0c02dedf10e78592")),
            HiroMatrixColumn(42, 8, HiroCrypto.unhex("319f13e6dd1f08fc")),
            HiroMatrixColumn(43, 4, HiroCrypto.unhex("a5f0b811e879dd6a")),
            HiroMatrixColumn(53, 128, HiroCrypto.unhex("066090dea861dd89"))
        )),
        HiroMatrixCodec(0, HiroCrypto.unhex("f6422f461856ee70"), listOf(
            HiroMatrixColumn(0, 64, HiroCrypto.unhex("77910621291e229b")),
            HiroMatrixColumn(9, 1, HiroCrypto.unhex("dc4e7b64676a1987")),
            HiroMatrixColumn(16, 8, HiroCrypto.unhex("142954a198dd23db")),
            HiroMatrixColumn(21, 32, HiroCrypto.unhex("973cb226a44bc0cd")),
            HiroMatrixColumn(25, 16, HiroCrypto.unhex("3d17b3853edb10ae")),
            HiroMatrixColumn(29, 4, HiroCrypto.unhex("7dfe43bca7ea816e")),
            HiroMatrixColumn(35, 128, HiroCrypto.unhex("d6a4af5d750a100e")),
            HiroMatrixColumn(59, 2, HiroCrypto.unhex("6f25166d15128856"))
        )),
        HiroMatrixCodec(0, HiroCrypto.unhex("717dd3b14a63e9d5"), listOf(
            HiroMatrixColumn(2, 2, HiroCrypto.unhex("2a60ce5215f4762d")),
            HiroMatrixColumn(14, 128, HiroCrypto.unhex("49353d310763f324")),
            HiroMatrixColumn(20, 8, HiroCrypto.unhex("70125a498cf29dbe")),
            HiroMatrixColumn(23, 32, HiroCrypto.unhex("665d89fc98dacc34")),
            HiroMatrixColumn(45, 16, HiroCrypto.unhex("6268756b7abed792")),
            HiroMatrixColumn(48, 64, HiroCrypto.unhex("c71b4c7612ff6e94")),
            HiroMatrixColumn(49, 4, HiroCrypto.unhex("486f32ae051fcc87")),
            HiroMatrixColumn(56, 1, HiroCrypto.unhex("5e8c508b6aea20b0"))
        )),
        HiroMatrixCodec(0, HiroCrypto.unhex("ed68fa637e1425a2"), listOf(
            HiroMatrixColumn(3, 16, HiroCrypto.unhex("a96bac64ea77d3bb")),
            HiroMatrixColumn(7, 4, HiroCrypto.unhex("702b75e5c6d5ba0e")),
            HiroMatrixColumn(11, 32, HiroCrypto.unhex("50b15580920ce2e5")),
            HiroMatrixColumn(38, 8, HiroCrypto.unhex("8bcddb18ba3b17cb")),
            HiroMatrixColumn(44, 2, HiroCrypto.unhex("0bfa16b0a8b4f62f")),
            HiroMatrixColumn(50, 1, HiroCrypto.unhex("8482f4124aff2666")),
            HiroMatrixColumn(51, 128, HiroCrypto.unhex("7c6d790ee3904a64")),
            HiroMatrixColumn(57, 64, HiroCrypto.unhex("5cf87798027d7447"))
        )),
    )
    val keyOutputMaps = HiroCrypto.unhex("f003970a9582e0adaea6c73b82472864bff739ba1f979d68ed4fca3a50840442")
}
