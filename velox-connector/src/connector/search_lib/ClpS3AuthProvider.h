/*
 * Copyright (c) Facebook, Inc. and its affiliates.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

#pragma once

#include <memory>
#include <string>
#include <string_view>

#include "connector/ClpConfig.h"

namespace Aws::Auth {
class AWSCredentialsProvider;
} // namespace Aws::Auth

namespace clp {
class ReaderInterface;
} // namespace clp

namespace facebook::velox::connector::clp {

class ClpS3AuthProvider {
 public:
  ClpS3AuthProvider(
      const config::ConfigBase& config,
      ClpConfig::S3AuthProvider mode);

  std::string constructS3Url(std::string_view splitPath) const;
  std::shared_ptr<::clp::ReaderInterface> openReader(
      const std::string& url) const;

 private:
  class AwsSdk;
  // Keep the SDK alive until the provider is destroyed.
  std::shared_ptr<const AwsSdk> sdk_;
  std::shared_ptr<Aws::Auth::AWSCredentialsProvider> credentialsProvider_;
  std::string endPoint_;
  std::string bucket_;
};

} // namespace facebook::velox::connector::clp
