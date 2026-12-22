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

#include "connector/search_lib/ClpS3AuthProvider.h"

#include <optional>
#include <utility>

#include <aws/core/Aws.h>
#include <aws/core/auth/AWSCredentialsProvider.h>
#include <aws/core/auth/AWSCredentialsProviderChain.h>

#include "clp/CurlGlobalInstance.hpp"
#include "clp/NetworkReader.hpp"
#include "clp/aws/AwsAuthenticationSigner.hpp"
#include "connector/search_lib/ClpS3Url.h"
#include "velox/common/base/Exceptions.h"
#include "velox/common/config/Config.h"

namespace facebook::velox::connector::clp {

namespace {

constexpr auto kAccessKeyId = "clp.s3-access-key-id";
constexpr auto kBucket = "clp.s3-bucket";
constexpr auto kEndPoint = "clp.s3-end-point";
constexpr auto kSecretAccessKey = "clp.s3-secret-access-key";
constexpr auto kSessionToken = "clp.s3-session-token";

} // namespace

class ClpS3AuthProvider::AwsSdk {
 public:
  AwsSdk() {
    // CLP manages process-wide libcurl initialization. OpenSSL initializes
    // itself.
    options_.httpOptions.initAndCleanupCurl = false;
    options_.cryptoOptions.initAndCleanupOpenSSL = false;
    Aws::InitAPI(options_);
  }

  ~AwsSdk() {
    Aws::ShutdownAPI(options_);
  }

 private:
  ::clp::CurlGlobalInstance curl_;
  Aws::SDKOptions options_;
};

ClpS3AuthProvider::ClpS3AuthProvider(
    const config::ConfigBase& config,
    ClpConfig::S3AuthProvider mode)
    : endPoint_(
          search_lib::normalizeS3EndPoint(
              config.get<std::string>(kEndPoint, ""))),
      bucket_(config.get<std::string>(kBucket, "")) {
  VELOX_CHECK(!endPoint_.empty(), "{} cannot be empty", kEndPoint);
  static const auto sdk = std::make_shared<AwsSdk>();
  sdk_ = sdk;

  if (ClpConfig::S3AuthProvider::kDefault == mode) {
    for (const auto* key : {kAccessKeyId, kSecretAccessKey, kSessionToken}) {
      VELOX_CHECK(
          !config.valueExists(key),
          "{} can't be set when {} is default",
          key,
          ClpConfig::kAuthProvider);
    }
    credentialsProvider_ =
        std::make_shared<Aws::Auth::DefaultAWSCredentialsProviderChain>();
  } else {
    const auto accessKey = config.get<std::string>(kAccessKeyId, "");
    const auto secretKey = config.get<std::string>(kSecretAccessKey, "");
    const auto token = config.get<std::string>(kSessionToken, "");
    VELOX_CHECK(!accessKey.empty(), "{} cannot be empty", kAccessKeyId);
    VELOX_CHECK(!secretKey.empty(), "{} cannot be empty", kSecretAccessKey);
    credentialsProvider_ =
        std::make_shared<Aws::Auth::SimpleAWSCredentialsProvider>(
            accessKey.c_str(), secretKey.c_str(), token.c_str());
  }
}

std::string ClpS3AuthProvider::constructS3Url(
    std::string_view splitPath) const {
  VELOX_CHECK(!splitPath.empty(), "splitPath cannot be empty");
  return search_lib::constructS3Url(endPoint_, bucket_, splitPath);
}

std::shared_ptr<::clp::ReaderInterface> ClpS3AuthProvider::openReader(
    const std::string& url) const {
  const auto credentials = credentialsProvider_->GetAWSCredentials();
  const auto& accessKey = credentials.GetAWSAccessKeyId();
  const auto& secretKey = credentials.GetAWSSecretKey();
  VELOX_USER_CHECK(
      !accessKey.empty() && !secretKey.empty() && !credentials.IsExpired(),
      "No valid AWS credentials available for S3");
  std::optional<std::string> token;
  if (!credentials.GetSessionToken().empty()) {
    token = credentials.GetSessionToken().c_str();
  }
  ::clp::aws::AwsAuthenticationSigner signer{
      accessKey.c_str(), secretKey.c_str(), std::move(token)};
  std::string signedUrl;
  const auto result =
      signer.generate_presigned_url(::clp::aws::S3Url{url}, signedUrl);
  VELOX_CHECK(
      result == ::clp::ErrorCode_Success, "Failed to sign S3 GET request");
  return std::make_shared<::clp::NetworkReader>(signedUrl);
}

} // namespace facebook::velox::connector::clp
