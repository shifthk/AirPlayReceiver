/*
 * dnssd backend for Android: builds the same TXT records as UxPlay's lib/mdnsd
 * backend but does no networking. The Kotlin side reads the records over JNI and
 * advertises them with NsdManager, because Android's own mDNS responder already
 * owns UDP port 5353.
 */

#include <assert.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#include "dnssd.h"
#include "dnssdint.h"
#include "global.h"
#include "utils.h"

#define TXT_MAX 1024

typedef struct {
    unsigned char bytes[TXT_MAX];
    int length;
} txt_record_t;

typedef struct dnssd_private_s {
    txt_record_t raop_record;
    txt_record_t airplay_record;
} dnssd_private_t;

static int txt_add(txt_record_t *txt, const char *key, const char *value)
{
    size_t key_len = strlen(key);
    size_t value_len = value ? strlen(value) : 0;
    size_t entry_len = key_len + 1 + value_len;

    if (entry_len > 255 || txt->length + 1 + (int) entry_len > TXT_MAX) {
        return -1;
    }
    txt->bytes[txt->length++] = (unsigned char) entry_len;
    memcpy(txt->bytes + txt->length, key, key_len);
    txt->length += (int) key_len;
    txt->bytes[txt->length++] = '=';
    if (value_len) {
        memcpy(txt->bytes + txt->length, value, value_len);
        txt->length += (int) value_len;
    }
    return 0;
}

static int build_raop_txt(dnssd_t *dnssd_public)
{
    dnssd_private_t *dnssd = (dnssd_private_t *) dnssd_public->dnssd_private;
    txt_record_t *txt = &dnssd->raop_record;
    char features[22] = {0};
    const char *pw = "false";
    const char *sf = RAOP_SF;

    switch (dnssd_public->pin_pw) {
    case 1:
        pw = "true";
        sf = "0x8c";
        break;
    case 2:
    case 3:
        pw = "true";
        sf = "0x84";
        break;
    default:
        break;
    }

    snprintf(features, sizeof(features), "0x%X,0x%X", dnssd_public->features1, dnssd_public->features2);
    txt->length = 0;

    return txt_add(txt, "ch", RAOP_CH) ||
           txt_add(txt, "cn", RAOP_CN) ||
           txt_add(txt, "da", RAOP_DA) ||
           txt_add(txt, "et", RAOP_ET) ||
           txt_add(txt, "vv", RAOP_VV) ||
           txt_add(txt, "ft", features) ||
           txt_add(txt, "am", GLOBAL_MODEL) ||
           txt_add(txt, "md", RAOP_MD) ||
           txt_add(txt, "rhd", RAOP_RHD) ||
           txt_add(txt, "pw", pw) ||
           txt_add(txt, "sr", RAOP_SR) ||
           txt_add(txt, "ss", RAOP_SS) ||
           txt_add(txt, "sv", RAOP_SV) ||
           txt_add(txt, "tp", RAOP_TP) ||
           txt_add(txt, "txtvers", RAOP_TXTVERS) ||
           txt_add(txt, "sf", sf) ||
           txt_add(txt, "vs", RAOP_VS) ||
           txt_add(txt, "vn", RAOP_VN) ||
           txt_add(txt, "pk", dnssd_public->pk);
}

static int build_airplay_txt(dnssd_t *dnssd_public)
{
    dnssd_private_t *dnssd = (dnssd_private_t *) dnssd_public->dnssd_private;
    txt_record_t *txt = &dnssd->airplay_record;
    char device_id[3 * MAX_HWADDR_LEN];
    char features[22] = {0};

    if (utils_hwaddr_airplay(device_id, sizeof(device_id), dnssd_public->hw_addr, dnssd_public->hw_addr_len) < 0) {
        return -1;
    }

    snprintf(features, sizeof(features), "0x%X,0x%X", dnssd_public->features1, dnssd_public->features2);
    txt->length = 0;

    return txt_add(txt, "deviceid", device_id) ||
           txt_add(txt, "features", features) ||
           txt_add(txt, "pw", dnssd_public->pin_pw ? "true" : "false") ||
           txt_add(txt, "flags", "0x4") ||
           txt_add(txt, "model", GLOBAL_MODEL) ||
           txt_add(txt, "pk", dnssd_public->pk) ||
           txt_add(txt, "pi", AIRPLAY_PI) ||
           txt_add(txt, "srcvers", AIRPLAY_SRCVERS) ||
           txt_add(txt, "vv", AIRPLAY_VV);
}

void *dnssd_private_init(dnssd_t *dnssd_public, int *error)
{
    (void) dnssd_public;
    dnssd_private_t *dnssd = (dnssd_private_t *) calloc(1, sizeof(dnssd_private_t));
    if (error) *error = dnssd ? DNSSD_ERROR_NOERROR : DNSSD_ERROR_OUTOFMEM;
    return dnssd;
}

void dnssd_private_unregister(void *dnssd_private)
{
    (void) dnssd_private;
}

void dnssd_private_destroy(void *dnssd_private)
{
    free(dnssd_private);
}

int dnssd_register_raop(dnssd_t *dnssd_public, unsigned short port)
{
    (void) port;
    assert(dnssd_public && dnssd_public->dnssd_private);
    return build_raop_txt(dnssd_public);
}

int dnssd_register_airplay(dnssd_t *dnssd_public, unsigned short port)
{
    (void) port;
    assert(dnssd_public && dnssd_public->dnssd_private);
    return build_airplay_txt(dnssd_public);
}

const char *dnssd_get_raop_txt(dnssd_t *dnssd_public, int *length)
{
    dnssd_private_t *dnssd = (dnssd_private_t *) dnssd_public->dnssd_private;
    *length = dnssd->raop_record.length;
    return (const char *) dnssd->raop_record.bytes;
}

const char *dnssd_get_airplay_txt(dnssd_t *dnssd_public, int *length)
{
    dnssd_private_t *dnssd = (dnssd_private_t *) dnssd_public->dnssd_private;
    *length = dnssd->airplay_record.length;
    return (const char *) dnssd->airplay_record.bytes;
}

void dnssd_unregister_raop(dnssd_t *dnssd_public)
{
    (void) dnssd_public;
}

void dnssd_unregister_airplay(dnssd_t *dnssd_public)
{
    (void) dnssd_public;
}

int dnssd_get_service_fd(dnssd_t *dnssd_public, int service)
{
    (void) dnssd_public;
    (void) service;
    return -1;
}

int dnssd_process_service(dnssd_t *dnssd_public, int service)
{
    (void) dnssd_public;
    (void) service;
    return 0;
}

void dnssd_error_text(int *error, const char *appname)
{
    (void) appname;
    fprintf(stderr, "dnssd (android backend) error %d\n", error ? *error : 0);
}
