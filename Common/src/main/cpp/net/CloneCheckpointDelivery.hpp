#pragma once

#include "CloneAcknowledgedDelivery.hpp"

// A checkpoint is committed only once both it and its pointer are acknowledged.
using CloneCheckpointDelivery = CloneAcknowledgedDelivery<32, 16 * 1024>;
