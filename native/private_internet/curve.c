// libsecp256k1 v0.8.0, compact settings approved for the phone and Apple apps.
// Source commit 6e2c8bc4ecdc6e71dbe7a368f360d8d453ce435d.
// Archive SHA-256 3fe9fd705f4fdf2fe90d6e04b6c1fedd7e8f244a119315886f6468f52c2dfc33.
#define ECMULT_WINDOW_SIZE 8
#define COMB_BLOCKS 11
#define COMB_TEETH 6
#define ENABLE_MODULE_ECDH 1
#define ENABLE_MODULE_EXTRAKEYS 1
#define ENABLE_MODULE_SCHNORRSIG 1
#define SECP256K1_NO_API_VISIBILITY_ATTRIBUTES 1
#include "secp256k1/src/secp256k1.c"
#include "secp256k1/src/precomputed_ecmult.c"
#include "secp256k1/src/precomputed_ecmult_gen.c"

#include <stdint.h>
#include <string.h>

#define NONET_CURVE_EXPORT __attribute__((visibility("default"), used))

static void clear_keypair(secp256k1_keypair *keypair) {
    volatile unsigned char *bytes = keypair->data;
    size_t index;
    for (index = 0; index < sizeof(keypair->data); ++index) {
        bytes[index] = 0;
    }
}

NONET_CURVE_EXPORT secp256k1_context *nonet_internet_curve_open(const uint8_t *seed) {
    secp256k1_context *context = secp256k1_context_create(SECP256K1_CONTEXT_NONE);
    if (context != NULL && !secp256k1_context_randomize(context, seed)) {
        secp256k1_context_destroy(context);
        return NULL;
    }
    return context;
}

NONET_CURVE_EXPORT void nonet_internet_curve_close(secp256k1_context *context) {
    secp256k1_context_destroy(context);
}

NONET_CURVE_EXPORT int nonet_internet_curve_public(
    const secp256k1_context *context, const uint8_t *secret, uint8_t *result
) {
    secp256k1_keypair keys;
    secp256k1_xonly_pubkey point;
    const int success = secp256k1_keypair_create(context, &keys, secret)
        && secp256k1_keypair_xonly_pub(context, &point, NULL, &keys)
        && secp256k1_xonly_pubkey_serialize(context, result, &point);
    clear_keypair(&keys);
    return success;
}

static int copy_x(uint8_t *out, const uint8_t *x, const uint8_t *y, void *data) {
    (void)y;
    (void)data;
    memcpy(out, x, 32);
    return 1;
}

NONET_CURVE_EXPORT int nonet_internet_curve_shared_x(
    const secp256k1_context *context, const uint8_t *secret,
    const uint8_t *peer, uint8_t *result
) {
    secp256k1_pubkey point;
    uint8_t compressed[33] = { 0x02 };
    memcpy(compressed + 1, peer, 32);
    return secp256k1_ec_pubkey_parse(context, &point, compressed, sizeof(compressed))
        && secp256k1_ecdh(context, result, &point, secret, copy_x, NULL);
}

NONET_CURVE_EXPORT int nonet_internet_curve_sign(
    const secp256k1_context *context, const uint8_t *message, size_t length,
    const uint8_t *secret, const uint8_t *auxiliary, uint8_t *result
) {
    secp256k1_keypair keys;
    secp256k1_schnorrsig_extraparams options = SECP256K1_SCHNORRSIG_EXTRAPARAMS_INIT;
    options.ndata = (void *)auxiliary;
    const int success = secp256k1_keypair_create(context, &keys, secret)
        && secp256k1_schnorrsig_sign_custom(context, result, message, length, &keys, &options);
    clear_keypair(&keys);
    return success;
}

NONET_CURVE_EXPORT int nonet_internet_curve_verify(
    const secp256k1_context *context, const uint8_t *message, size_t length,
    const uint8_t *public_key, const uint8_t *signature
) {
    secp256k1_xonly_pubkey point;
    return secp256k1_xonly_pubkey_parse(context, &point, public_key)
        && secp256k1_schnorrsig_verify(context, signature, message, length, &point);
}
