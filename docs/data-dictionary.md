# Data dictionary (generated)

## JCCCRCardChange

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCCRCardChange`  
Batch wrapper element: `BatchJCCCRCardChange`

### EV_JCCCRCARDCHANGE

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |
| T24_ID | NUMBER | `id` |  |
| APPROVED_LIMIT | STRING | `approvedLimit` |  |
| AUDIT_DATE_TIME | NUMBER | `auditDateTime` |  |
| AUDITOR_CODE | STRING | `auditorCode` |  |
| AUTHORISER | STRING | `authoriser` |  |
| AVAILABLE_LIMIT | STRING | `availableLimit` |  |
| BASE_CARD_NUMBER | NUMBER | `baseCardNumber` |  |
| BASE_SUPPLEMENTARY | STRING | `baseSupplementary` |  |
| CARD_STATUS | STRING | `cardStatus` |  |
| CARD_STATUS_CHANGE_DATE | DATE | `cardStatusChangeDate` |  |
| CARD_SUB_STATUS | STRING | `cardSubStatus` |  |
| CARD_SUB_STATUS_CHANGE_DATE | DATE | `cardSubStatusChangeDate` |  |
| CO_CODE | STRING | `coCode` |  |
| COMPANY_EMBOSSING_NAME | STRING | `companyEmbossingName` |  |
| CONTRACT_STATUS | STRING | `contractStatus` |  |
| CONTRACT_STATUS_CHANGE_DATE | DATE | `contractStatusChangeDate` |  |
| CURR_NO | NUMBER | `currNo` |  |
| CURRENCY | STRING | `currency` |  |
| CUST_STATUS | STRING | `custStatus` |  |
| CUST_STATUS_CHANGE_DATE | DATE | `custStatusChangeDate` |  |
| CUSTOMER_EMBOSSING_NAME | STRING | `customerEmbossingName` |  |
| CUSTOMER_ID | NUMBER | `customerId` |  |
| CUSTOMER_NAME | STRING | `customerName` |  |
| DAO | NUMBER | `dao` |  |
| DEPT_CODE | STRING | `deptCode` |  |
| DOUBTFUL_AMT | STRING | `doubtfulAmt` |  |
| DOUBTFUL_DATE | DATE | `doubtfulDate` |  |
| EXPIRY_DATE | DATE | `expiryDate` |  |
| FILE_NAME | STRING | `fileName` |  |
| ID1 | NUMBER | `id1` |  |
| ISSUE_DATE | DATE | `issueDate` |  |
| LEGAL_ID | STRING | `legalId` |  |
| MIN_AMOUNT | STRING | `minAmount` |  |
| OTHER_OBLIGATION | STRING | `otherObligation` |  |
| PRODUCT | NUMBER | `product` |  |
| PRODUCT_CODE | STRING | `productCode` |  |
| RECORD_STATUS | STRING | `recordStatus` |  |
| REPAYMENT_ACCOUNT | STRING | `repaymentAccount` |  |
| REPAYMENT_TYPE | STRING | `repaymentType` |  |
| RISK_LEVEL | STRING | `riskLevel` |  |
| STANDING_ORDER_ACCT | STRING | `standingOrderAcct` |  |
| STMT_STATUS | STRING | `stmtStatus` |  |
| STMT_STATUS_CHANGE_DATE | DATE | `stmtStatusChangeDate` |  |
| SUPP_CUSTOMER_ID | NUMBER | `suppCustomerId` |  |
| SUPP_CUSTOMER_NAME | STRING | `suppCustomerName` |  |
| SUPP_LEGAL_ID | STRING | `suppLegalId` |  |
| USED_LIMIT | STRING | `usedLimit` |  |

### EV_JCCCRCARDCHANGE_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCCRCARDCHANGE_DATE_TIME

Child table - one row per `dateTimeList/dateTime`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| DATE_TIME_IDX | INTEGER | `./@index` |  |
| DATE_TIME | NUMBER | `.` |  |

### EV_JCCCRCARDCHANGE_DELIQ_DATE_GROUP

Child table - one row per `deliqDateGroup`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| DELIQ_DATE_GROUP_IDX | INTEGER | `./@index` |  |
| DELIQ_DATE | DATE | `deliqDate` |  |
| DELIQ_AMOUNT | STRING | `deliqAmount` |  |

### EV_JCCCRCARDCHANGE_INPUTTER

Child table - one row per `inputterList/inputter`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| INPUTTER_IDX | INTEGER | `./@index` |  |
| INPUTTER | STRING | `.` |  |

### EV_JCCCRCARDCHANGE_SUPP_CARD_NUMBER

Child table - one row per `suppCardNumberList/suppCardNumber`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| SUPP_CARD_NUMBER_IDX | INTEGER | `./@index` |  |
| SUPP_CARD_NUMBER | NUMBER | `.` |  |

## JCCCardAccounting

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCCardAccounting`  
Batch wrapper element: `BatchJCCCardAccounting`

### EV_JCCCARDACCOUNTING

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |

### EV_JCCCARDACCOUNTING_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCCARDACCOUNTING_ENTRYBALANCE

Child table - one row per `entrybalance`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| PROCESSING_TIME | STRING | `processingTime` |  |
| SEQUENCE_NUMBER | STRING | `sequenceNumber` |  |
| GROUP_IDENTIFIER | STRING | `groupIdentifier` |  |

### EV_JCCCARDACCOUNTING_ENTRY_DETAILS

Child table - one row per `entrybalance/entryDetails`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| ENTRYBALANCE_POS | INTEGER | position of `..` among its siblings | Position (1..n) of the enclosing entrybalance element |
| ENTRY_ID | STRING | `entryId` |  |
| ENTRY_TYPE | STRING | `entryType` |  |
| ACCOUNTING_DATE | STRING | `accountingDate` |  |
| DEAL_NUMBER | STRING | `dealNumber` |  |
| ACCOUNT_ID | STRING | `accountId` |  |
| COMPANY_ID | STRING | `companyId` |  |
| PARTY_ID | STRING | `partyId` |  |
| OFFICER_ID | STRING | `officerId` |  |
| TRANSACTION_ID | STRING | `transactionId` |  |
| AMOUNT_LCY | STRING | `amountLcy` |  |
| THEIR_REFERENCE | STRING | `theirReference` |  |
| NARRATIVE | STRING | `narrative` |  |
| MATURITY_DATE | STRING | `maturityDate` |  |
| PL_CATEGORY | STRING | `plCategory` |  |
| PRODUCT_CATEGORY | STRING | `productCategory` |  |
| VALUE_DATE | STRING | `valueDate` |  |
| CURRENCY | STRING | `currency` |  |
| AMOUNT_FCY | STRING | `amountFcy` |  |
| EXCHANGE_RATE | STRING | `exchangeRate` |  |
| OUR_REFERENCE | STRING | `ourReference` |  |
| REVERSAL_MARKER | STRING | `reversalMarker` |  |
| EXPOSURE_DATE | STRING | `exposureDate` |  |
| DEPARTMENT_CODE | STRING | `departmentCode` |  |
| TRANS_REFERENCE | STRING | `transReference` |  |
| SYSTEM_ID | STRING | `systemId` |  |
| BOOKING_DATE | STRING | `bookingDate` |  |
| ORIG_LOCAL_EQUIV | STRING | `origLocalEquiv` |  |
| ORIGINAL_AMOUNT | STRING | `originalAmount` |  |
| ORIGINAL_CCY | STRING | `originalCcy` |  |
| ORIGINAL_ACCT | STRING | `originalAcct` |  |
| ORIGINAL_EXCH_RATE | STRING | `originalExchRate` |  |
| ORIGINAL_AMOUNT_LCY | STRING | `originalAmountLcy` |  |
| TRADE_DATE | STRING | `tradeDate` |  |
| PROCESSING_DATE | STRING | `processingDate` |  |
| RECORD_STATUS | STRING | `recordStatus` |  |
| POSITION_TYPE | STRING | `positionType` |  |
| CURRENCY_MARKET | STRING | `currencyMarket` |  |
| CLOSE_OUT_FLAG | STRING | `closeOutFlag` |  |
| AA_ITEM_REF | STRING | `aaItemRef` |  |
| CRF_TYPE | STRING | `crfType` |  |
| CONSOL_KEY | STRING | `consolKey` |  |
| CONSOL_KEY_TYPE | STRING | `consolKeyType` |  |
| REPORTING_TYPE | STRING | `reportingType` |  |
| REPORTING_DATE | STRING | `reportingDate` |  |
| CURR_NO | STRING | `currNo` |  |
| INPUTTER | STRING | `inputter` |  |
| AUTHORISER | STRING | `authoriser` |  |
| CONTRACT_ID | STRING | `contractId` |  |
| PRODUCT | STRING | `product` |  |
| APPLICATION | STRING | `application` |  |
| INTEREST_RATE | STRING | `interestRate` |  |
| INTEREST_BASIS | STRING | `interestBasis` |  |
| INTEREST_SPREAD | STRING | `interestSpread` |  |
| LIMIT_REF | STRING | `limitRef` |  |
| CONTRACT_VALUE_DATE | STRING | `contractValueDate` |  |
| ACCOUNTING_COMPANY | STRING | `accountingCompany` |  |
| BALANCE_DATE | STRING | `balanceDate` |  |
| BALANCE_TYPE | STRING | `balanceType` |  |
| BALANCE | STRING | `balance` |  |
| BALANCE_LCY | STRING | `balanceLcy` |  |
| CREDIT_MVMT | STRING | `creditMvmt` |  |
| CREDIT_MVMT_LCY | STRING | `creditMvmtLcy` |  |
| DEBIT_MVMT | STRING | `debitMvmt` |  |
| DEBIT_MVMT_LCY | STRING | `debitMvmtLcy` |  |
| ACCOUNT_BALANCE_TYPE | STRING | `accountBalanceType` |  |
| ORIG_MAT_DATE | STRING | `origMatDate` |  |
| AVAILABLE_DATE | STRING | `availableDate` |  |
| AVAILABLE_BALANCE | STRING | `availableBalance` |  |
| ONLINE_CLEARED_BAL | STRING | `onlineClearedBal` |  |
| DATA_SOURCE | STRING | `dataSource` |  |
| UNIQUE_PROCESSING_TIME | STRING | `uniqueProcessingTime` |  |

## JCCCustCardUpdate

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCCustCardUpdate`  
Batch wrapper element: `BatchJCCCustCardUpdate`

### EV_JCCCUSTCARDUPDATE

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |
| T24_ID | STRING | `id` |  |
| NATIONALITY | STRING | `nationality` |  |
| RESIDENCE | STRING | `residence` |  |
| CUST_LEGAL_STAT | NUMBER | `custLegalStat` |  |
| L_ID_DOC_SERIE | STRING | `lIdDocSerie` |  |
| RES_TOWN | STRING | `resTown` |  |
| COUNTRY_RES | STRING | `countryRes` |  |
| POST_CODE_RES | STRING | `postCodeRes` |  |
| SECTOR | NUMBER | `sector` |  |
| ACCOUNT_OFFICER | STRING | `accountOfficer` |  |

### EV_JCCCUSTCARDUPDATE_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCCUSTCARDUPDATE_LEGAL_ID

Child table - one row per `legalIdGroup`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| LEGAL_ID_GROUP_IDX | INTEGER | `./@index` |  |
| LEGAL_ID | STRING | `legalId` |  |

### EV_JCCCUSTCARDUPDATE_STREET

Child table - one row per `streetList/street`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| STREET_LANGUAGE | STRING | `./@language` |  |
| STREET | STRING | `.` |  |

### EV_JCCCUSTCARDUPDATE_ADDRESS

Child table - one row per `addressList/address`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| ADDRESS_LANGUAGE | STRING | `./@language` |  |
| ADDRESS_IDX | INTEGER | `./@index` |  |
| ADDRESS | STRING | `.` |  |

### EV_JCCCUSTCARDUPDATE_COUNTRY

Child table - one row per `countryList/country`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| COUNTRY_LANGUAGE | STRING | `./@language` |  |
| COUNTRY | STRING | `.` |  |

### EV_JCCCUSTCARDUPDATE_POST_CODE

Child table - one row per `postCodeList/postCode`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| POST_CODE_LANGUAGE | STRING | `./@language` |  |
| POST_CODE | STRING | `.` |  |

### EV_JCCCUSTCARDUPDATE_PHONE1

Child table - one row per `phone1Group`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| PHONE1_GROUP_IDX | INTEGER | `./@index` |  |
| PHONE1 | STRING | `phone1` |  |

### EV_JCCCUSTCARDUPDATE_CUST_OFF_PHONE

Child table - one row per `custOffPhoneGroup/custOffPhoneSubGroup`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUST_OFF_PHONE_GROUP_IDX | INTEGER | `../@index` |  |
| CUST_OFF_PHONE_SUB_GROUP_IDX | INTEGER | `./@index` |  |
| CUST_OFF_PHONE | NUMBER | `custOffPhone` |  |

### EV_JCCCUSTCARDUPDATE_RES_STREET

Child table - one row per `resStreetList/resStreet`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| RES_STREET_IDX | INTEGER | `./@index` |  |
| RES_STREET | STRING | `.` |  |

### EV_JCCCUSTCARDUPDATE_CUST_RES_PHONE

Child table - one row per `custResPhoneGroup/custResPhoneSubGroup`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUST_RES_PHONE_GROUP_IDX | INTEGER | `../@index` |  |
| CUST_RES_PHONE_SUB_GROUP_IDX | INTEGER | `./@index` |  |
| CUST_RES_PHONE | NUMBER | `custResPhone` |  |

### EV_JCCCUSTCARDUPDATE_CUST_MOBILE_ADD

Child table - one row per `custMobileAddGroup/custMobileAddSubGroup`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUST_MOBILE_ADD_GROUP_IDX | INTEGER | `../@index` |  |
| CUST_MOBILE_ADD_SUB_GROUP_IDX | INTEGER | `./@index` |  |
| CUST_MOBILE_ADD | STRING | `custMobileAdd` |  |

## JCCDBCardChange

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCDBCardChange`  
Batch wrapper element: `BatchJCCDBCardChange`

### EV_JCCDBCARDCHANGE

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |
| T24_ID | NUMBER | `id` |  |
| AUDIT_DATE_TIME | NUMBER | `auditDateTime` |  |
| AUDITOR_CODE | STRING | `auditorCode` |  |
| AUTHORISER | STRING | `authoriser` |  |
| BASE_CARD_NUMBER | NUMBER | `baseCardNumber` |  |
| BASE_SUPPLEMENTARY | STRING | `baseSupplementary` |  |
| CARD_DAILY_LIMIT | NUMBER | `cardDailyLimit` |  |
| CARD_STATUS | STRING | `cardStatus` |  |
| CO_CODE | STRING | `coCode` |  |
| COMPANY_EMBOSSING_NAME | STRING | `companyEmbossingName` |  |
| CURR_NO | NUMBER | `currNo` |  |
| CURRENCY | STRING | `currency` |  |
| CUST_STATUS | STRING | `custStatus` |  |
| CUSTOMER_EMBOSSING_NAME | STRING | `customerEmbossingName` |  |
| CUSTOMER_ID | NUMBER | `customerId` |  |
| CUSTOMER_NAME | STRING | `customerName` |  |
| DAO | NUMBER | `dao` |  |
| DEPT_CODE | STRING | `deptCode` |  |
| EMPLOYER_ACCT | NUMBER | `employerAcct` |  |
| EMPLOYER_CODE | STRING | `employerCode` |  |
| EXPIRY_DATE | DATE | `expiryDate` |  |
| FILE_NAME | STRING | `fileName` |  |
| ISSUE_DATE | DATE | `issueDate` |  |
| LEGAL_ID | STRING | `legalId` |  |
| PRODUCT | STRING | `product` |  |
| PRODUCT_CODE | STRING | `productCode` |  |
| RECORD_STATUS | STRING | `recordStatus` |  |
| RISK_LEVEL | STRING | `riskLevel` |  |
| SUPP_CUSTOMER_ID | NUMBER | `suppCustomerId` |  |
| SUPP_CUSTOMER_NAME | STRING | `suppCustomerName` |  |
| SUPP_LEGAL_ID | NUMBER | `suppLegalId` |  |

### EV_JCCDBCARDCHANGE_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCDBCARDCHANGE_ACCOUNT_NUMBER

Child table - one row per `accountNumberList/accountNumber`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| ACCOUNT_NUMBER_IDX | INTEGER | `./@index` |  |
| ACCOUNT_NUMBER | STRING | `.` |  |

### EV_JCCDBCARDCHANGE_DATE_TIME

Child table - one row per `dateTimeList/dateTime`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| DATE_TIME_IDX | INTEGER | `./@index` |  |
| DATE_TIME | NUMBER | `.` |  |

### EV_JCCDBCARDCHANGE_INPUTTER

Child table - one row per `inputterList/inputter`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| INPUTTER_IDX | INTEGER | `./@index` |  |
| INPUTTER | STRING | `.` |  |

### EV_JCCDBCARDCHANGE_SUPP_CARD_NUMBER

Child table - one row per `suppCardNumberList/suppCardNumber`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| SUPP_CARD_NUMBER_IDX | INTEGER | `./@index` |  |
| SUPP_CARD_NUMBER | NUMBER | `.` |  |

## JCCDBCardRequest

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCDBCardRequest`  
Batch wrapper element: `BatchJCCDBCardRequest`

### EV_JCCDBCARDREQUEST

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |
| T24_ID | STRING | `id` |  |
| ACTION | NUMBER | `action` |  |
| PRODUCT_CODE | NUMBER | `productCode` |  |
| DAO | STRING | `dao` |  |
| BASE_SUPPLEMENTARY | STRING | `baseSupplementary` |  |
| BASE_CUSTOMER_ID | NUMBER | `baseCustomerId` |  |
| BASE_LEGAL_ID | NUMBER | `baseLegalId` |  |
| BASE_CARD_NUMBER | NUMBER | `baseCardNumber` |  |
| PRIMARY_ACCOUNT | NUMBER | `primaryAccount` |  |
| NEW_PRIMARY_ACCOUNT | NUMBER | `newPrimaryAccount` |  |
| PRIMARY_CURRENCY | STRING | `primaryCurrency` |  |
| CUSTOMER_EMBOSSING_NAME | STRING | `customerEmbossingName` |  |
| SUPP_LEGAL_ID | STRING | `suppLegalId` |  |
| SUPP_CUSTOMER_ID | NUMBER | `suppCustomerId` |  |
| CARD_DAILY_LIMIT | STRING | `cardDailyLimit` |  |

### EV_JCCDBCARDREQUEST_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCDBCARDREQUEST_OTHER_ACCT_NUMBER_GROUP

Child table - one row per `otherAcctNumberGroup`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| OTHER_ACCT_NUMBER_GROUP_IDX | INTEGER | `./@index` |  |
| OTHER_ACCT_NUMBER | NUMBER | `otherAcctNumber` |  |
| ACCT_NO_CURRENCY | STRING | `acctNoCurrency` |  |

## JCCFTCardUpdate

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCFTCardUpdate`  
Batch wrapper element: `BatchJCCFTCardUpdate`

### EV_JCCFTCARDUPDATE

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |
| T24_ID | STRING | `id` |  |
| CARD_NUM | NUMBER | `cardNum` |  |
| RECORD_STATUS | STRING | `recordStatus` |  |
| AMOUNT_CREDITED | STRING | `amountCredited` |  |
| CREDIT_VALUE_DATE | DATE | `creditValueDate` |  |
| CARD_PRODUCT | STRING | `cardProduct` |  |
| DEBIT_ACCT_NO | STRING | `debitAcctNo` |  |
| CREDIT_ACCT_NO | STRING | `creditAcctNo` |  |
| CURR_CODE | STRING | `currCode` |  |

### EV_JCCFTCARDUPDATE_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCFTCARDUPDATE_INPUTTER

Child table - one row per `inputterList/inputter`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| INPUTTER_IDX | INTEGER | `./@index` |  |
| INPUTTER | STRING | `.` |  |

### EV_JCCFTCARDUPDATE_DATE_TIME

Child table - one row per `dateTimeList/dateTime`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| DATE_TIME_IDX | INTEGER | `./@index` |  |
| DATE_TIME | NUMBER | `.` |  |

## JCCFTCardUpdateR

Namespace: `http://www.temenos.com/T24/event/CYJCCCardIF/JCCFTCardUpdateR`  
Batch wrapper element: `BatchJCCFTCardUpdateR`

### EV_JCCFTCARDUPDATER

Main table - one row per event. Key: (RAW_ID, EVT_SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| EC_APPLICATION | STRING | `eventCommon/application` |  |
| EC_COMPANY_ID | STRING | `eventCommon/companyId` |  |
| EC_OPERATOR | STRING | `eventCommon/operator` |  |
| EC_TODAY | DATE | `eventCommon/today` |  |
| EC_TRANSACTION_STAGE | STRING | `eventCommon/transactionStage` |  |
| EC_EVENT_ID | STRING | `eventCommon/eventId` |  |
| EC_CREATION_TIME | DATETIME | `eventCommon/creationTime` |  |
| T24_ID | STRING | `id` |  |
| CARD_NUM | NUMBER | `cardNum` |  |
| RECORD_STATUS | STRING | `recordStatus` |  |
| AMOUNT_CREDITED | STRING | `amountCredited` |  |
| CREDIT_VALUE_DATE | DATE | `creditValueDate` |  |
| CARD_PRODUCT | STRING | `cardProduct` |  |
| DEBIT_ACCT_NO | STRING | `debitAcctNo` |  |
| CREDIT_ACCT_NO | STRING | `creditAcctNo` |  |
| CURR_CODE | STRING | `currCode` |  |

### EV_JCCFTCARDUPDATER_CUSTOM_COMMON

Child table - one row per `eventCommon/customCommon`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| CUSTOM_COMMON_NAME | STRING | `./@name` |  |
| EC_CUSTOM_COMMON | STRING | `.` |  |

### EV_JCCFTCARDUPDATER_INPUTTER

Child table - one row per `inputterList/inputter`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| INPUTTER_IDX | INTEGER | `./@index` |  |
| INPUTTER | STRING | `.` |  |

### EV_JCCFTCARDUPDATER_DATE_TIME

Child table - one row per `dateTimeList/dateTime`. Key: (RAW_ID, EVT_SEQ, SEQ).

| Column | Type | XML source (relative to row element) | T24 field |
|---|---|---|---|
| DATE_TIME_IDX | INTEGER | `./@index` |  |
| DATE_TIME | NUMBER | `.` |  |
