<?php

namespace FlowCatalyst\Generated\Normalizer;

use Jane\Component\JsonSchemaRuntime\Reference;
use FlowCatalyst\Generated\Runtime\Normalizer\CheckArray;
use FlowCatalyst\Generated\Runtime\Normalizer\ValidatorTrait;
use Symfony\Component\Serializer\Normalizer\DenormalizerAwareInterface;
use Symfony\Component\Serializer\Normalizer\DenormalizerAwareTrait;
use Symfony\Component\Serializer\Normalizer\DenormalizerInterface;
use Symfony\Component\Serializer\Normalizer\NormalizerAwareInterface;
use Symfony\Component\Serializer\Normalizer\NormalizerAwareTrait;
use Symfony\Component\Serializer\Normalizer\NormalizerInterface;
class RawEventResponseNormalizer implements DenormalizerInterface, NormalizerInterface, DenormalizerAwareInterface, NormalizerAwareInterface
{
    use DenormalizerAwareTrait;
    use NormalizerAwareTrait;
    use CheckArray;
    use ValidatorTrait;
    public function supportsDenormalization(mixed $data, string $type, ?string $format = null, array $context = []): bool
    {
        return $type === \FlowCatalyst\Generated\Model\RawEventResponse::class;
    }
    public function supportsNormalization(mixed $data, ?string $format = null, array $context = []): bool
    {
        return is_object($data) && get_class($data) === \FlowCatalyst\Generated\Model\RawEventResponse::class;
    }
    public function denormalize(mixed $data, string $type, ?string $format = null, array $context = []): mixed
    {
        $object = new \FlowCatalyst\Generated\Model\RawEventResponse();
        if (null === $data || false === \is_array($data)) {
            return $object;
        }
        if (isset($data['$ref']) && !isset($data['type']) && !isset($data['properties']) && !isset($data['allOf'])) {
            return new Reference($data['$ref'], $context['document-origin']);
        }
        if (isset($data['$recursiveRef'])) {
            return new Reference($data['$recursiveRef'], $context['document-origin']);
        }
        if (\array_key_exists('dataOffloaded', $data) && \is_int($data['dataOffloaded'])) {
            $data['dataOffloaded'] = (bool) $data['dataOffloaded'];
        }
        if (\array_key_exists('dataUnavailable', $data) && \is_int($data['dataUnavailable'])) {
            $data['dataUnavailable'] = (bool) $data['dataUnavailable'];
        }
        if (\array_key_exists('$schema', $data) && $data['$schema'] !== null) {
            $object->setDollarSchema($data['$schema']);
        }
        elseif (\array_key_exists('$schema', $data) && $data['$schema'] === null) {
            $object->setDollarSchema(null);
        }
        if (\array_key_exists('causationId', $data) && $data['causationId'] !== null) {
            $object->setCausationId($data['causationId']);
        }
        elseif (\array_key_exists('causationId', $data) && $data['causationId'] === null) {
            $object->setCausationId(null);
        }
        if (\array_key_exists('clientId', $data) && $data['clientId'] !== null) {
            $object->setClientId($data['clientId']);
        }
        elseif (\array_key_exists('clientId', $data) && $data['clientId'] === null) {
            $object->setClientId(null);
        }
        if (\array_key_exists('contextData', $data) && $data['contextData'] !== null) {
            $values = [];
            foreach ($data['contextData'] as $value) {
                $values[] = $this->denormalizer->denormalize($value, \FlowCatalyst\Generated\Model\ContextEntryDTO::class, 'json', $context);
            }
            $object->setContextData($values);
        }
        elseif (\array_key_exists('contextData', $data) && $data['contextData'] === null) {
            $object->setContextData(null);
        }
        if (\array_key_exists('correlationId', $data) && $data['correlationId'] !== null) {
            $object->setCorrelationId($data['correlationId']);
        }
        elseif (\array_key_exists('correlationId', $data) && $data['correlationId'] === null) {
            $object->setCorrelationId(null);
        }
        if (\array_key_exists('data', $data) && $data['data'] !== null) {
            $object->setData($data['data']);
        }
        elseif (\array_key_exists('data', $data) && $data['data'] === null) {
            $object->setData(null);
        }
        if (\array_key_exists('dataOffloaded', $data) && $data['dataOffloaded'] !== null) {
            $object->setDataOffloaded($data['dataOffloaded']);
        }
        elseif (\array_key_exists('dataOffloaded', $data) && $data['dataOffloaded'] === null) {
            $object->setDataOffloaded(null);
        }
        if (\array_key_exists('dataSize', $data) && $data['dataSize'] !== null) {
            $object->setDataSize($data['dataSize']);
        }
        elseif (\array_key_exists('dataSize', $data) && $data['dataSize'] === null) {
            $object->setDataSize(null);
        }
        if (\array_key_exists('dataUnavailable', $data) && $data['dataUnavailable'] !== null) {
            $object->setDataUnavailable($data['dataUnavailable']);
        }
        elseif (\array_key_exists('dataUnavailable', $data) && $data['dataUnavailable'] === null) {
            $object->setDataUnavailable(null);
        }
        if (\array_key_exists('deduplicationId', $data) && $data['deduplicationId'] !== null) {
            $object->setDeduplicationId($data['deduplicationId']);
        }
        elseif (\array_key_exists('deduplicationId', $data) && $data['deduplicationId'] === null) {
            $object->setDeduplicationId(null);
        }
        if (\array_key_exists('eventType', $data) && $data['eventType'] !== null) {
            $object->setEventType($data['eventType']);
        }
        elseif (\array_key_exists('eventType', $data) && $data['eventType'] === null) {
            $object->setEventType(null);
        }
        if (\array_key_exists('id', $data) && $data['id'] !== null) {
            $object->setId($data['id']);
        }
        elseif (\array_key_exists('id', $data) && $data['id'] === null) {
            $object->setId(null);
        }
        if (\array_key_exists('messageGroup', $data) && $data['messageGroup'] !== null) {
            $object->setMessageGroup($data['messageGroup']);
        }
        elseif (\array_key_exists('messageGroup', $data) && $data['messageGroup'] === null) {
            $object->setMessageGroup(null);
        }
        if (\array_key_exists('source', $data) && $data['source'] !== null) {
            $object->setSource($data['source']);
        }
        elseif (\array_key_exists('source', $data) && $data['source'] === null) {
            $object->setSource(null);
        }
        if (\array_key_exists('specVersion', $data) && $data['specVersion'] !== null) {
            $object->setSpecVersion($data['specVersion']);
        }
        elseif (\array_key_exists('specVersion', $data) && $data['specVersion'] === null) {
            $object->setSpecVersion(null);
        }
        if (\array_key_exists('subject', $data) && $data['subject'] !== null) {
            $object->setSubject($data['subject']);
        }
        elseif (\array_key_exists('subject', $data) && $data['subject'] === null) {
            $object->setSubject(null);
        }
        if (\array_key_exists('time', $data) && $data['time'] !== null) {
            $date = \DateTime::createFromFormat('Y-m-d\TH:i:sP', $data['time']);
            if (false === $date) {
                if (is_string($data['time']) and 1 === preg_match('/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}(?:\.\d+)?(?:Z|[+-]\d{2}:\d{2})$/', $data['time'])) {
                    try {
                        $date = new \DateTime($data['time']);
                    } catch (\Exception) {
                        throw new \FlowCatalyst\Generated\Runtime\Normalizer\InvalidDateException($data['time'], 'Y-m-d\TH:i:sP');
                    }
                } else {
                    throw new \FlowCatalyst\Generated\Runtime\Normalizer\InvalidDateException($data['time'], 'Y-m-d\TH:i:sP');
                }
            }
            $object->setTime($date);
        }
        elseif (\array_key_exists('time', $data) && $data['time'] === null) {
            $object->setTime(null);
        }
        return $object;
    }
    public function normalize(mixed $data, ?string $format = null, array $context = []): array|string|int|float|bool|\ArrayObject|null
    {
        $dataArray = [];
        if ($data->isInitialized('causationId') && null !== $data->getCausationId()) {
            $dataArray['causationId'] = $data->getCausationId();
        }
        if ($data->isInitialized('clientId') && null !== $data->getClientId()) {
            $dataArray['clientId'] = $data->getClientId();
        }
        if ($data->isInitialized('contextData') && null !== $data->getContextData()) {
            $values = [];
            foreach ($data->getContextData() as $value) {
                $values[] = $value === null ? null : new \FlowCatalyst\Generated\Runtime\JsonObject($this->normalizer->normalize($value, 'json', $context));
            }
            $dataArray['contextData'] = $values;
        }
        if ($data->isInitialized('correlationId') && null !== $data->getCorrelationId()) {
            $dataArray['correlationId'] = $data->getCorrelationId();
        }
        if ($data->isInitialized('data') && null !== $data->getData()) {
            $dataArray['data'] = $data->getData();
        }
        if ($data->isInitialized('dataOffloaded') && null !== $data->getDataOffloaded()) {
            $dataArray['dataOffloaded'] = $data->getDataOffloaded();
        }
        if ($data->isInitialized('dataSize') && null !== $data->getDataSize()) {
            $dataArray['dataSize'] = $data->getDataSize();
        }
        if ($data->isInitialized('dataUnavailable') && null !== $data->getDataUnavailable()) {
            $dataArray['dataUnavailable'] = $data->getDataUnavailable();
        }
        if ($data->isInitialized('deduplicationId') && null !== $data->getDeduplicationId()) {
            $dataArray['deduplicationId'] = $data->getDeduplicationId();
        }
        $dataArray['eventType'] = $data->getEventType();
        $dataArray['id'] = $data->getId();
        if ($data->isInitialized('messageGroup') && null !== $data->getMessageGroup()) {
            $dataArray['messageGroup'] = $data->getMessageGroup();
        }
        $dataArray['source'] = $data->getSource();
        $dataArray['specVersion'] = $data->getSpecVersion();
        if ($data->isInitialized('subject') && null !== $data->getSubject()) {
            $dataArray['subject'] = $data->getSubject();
        }
        $dataArray['time'] = $data->getTime()->format('Y-m-d\TH:i:sP');
        return $dataArray;
    }
    public function getSupportedTypes(?string $format = null): array
    {
        return [\FlowCatalyst\Generated\Model\RawEventResponse::class => false];
    }
}