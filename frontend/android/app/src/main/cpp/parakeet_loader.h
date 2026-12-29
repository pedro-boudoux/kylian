#pragma once

#include "parakeet.h"

#include <string>

/**
 * Loads a model like parakeet_init_from_file_with_params(), but on several cores: most of the work is
 * arranging the weights the way that the processor reads them fastest. Returns nullptr if it cannot be loaded.
 */
parakeet_context * load_parakeet(const std::string & path, parakeet_context_params params);
