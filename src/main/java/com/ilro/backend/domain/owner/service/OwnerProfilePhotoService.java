package com.ilro.backend.domain.owner.service;

import com.ilro.backend.domain.auth.service.OwnerAccessPolicy;
import com.ilro.backend.domain.owner.entity.OwnerProfilePhoto;
import com.ilro.backend.domain.owner.repository.OwnerProfilePhotoRepository;
import com.ilro.backend.domain.owner.repository.OwnerRepository;
import com.ilro.backend.global.exception.BusinessException;
import com.ilro.backend.global.exception.CommonErrorCode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;

@Service
@RequiredArgsConstructor
public class OwnerProfilePhotoService {
    private static final int MAX_BYTES = 256 * 1024;
    private final OwnerProfilePhotoRepository photos;
    private final OwnerRepository owners;
    private final OwnerAccessPolicy access;

    public byte[] get(Long ownerId) {
        return photos.findById(ownerId).map(OwnerProfilePhoto::getJpeg).orElse(null);
    }

    @Transactional
    public byte[] replace(Long ownerId, InputStream input) throws IOException {
        byte[] photo = thumbnail(input.readNBytes(MAX_BYTES + 1));
        // 탈퇴와 동시에 요청해도 탈퇴한 업체의 사진이 다시 생기지 않도록 한다.
        access.check(owners.findByIdForUpdate(ownerId)
                .orElseThrow(() -> new BusinessException(CommonErrorCode.UNAUTHORIZED)));
        return photos.save(new OwnerProfilePhoto(ownerId, photo)).getJpeg();
    }

    public void delete(Long ownerId) {
        photos.deleteById(ownerId);
    }

    // 픽셀 수를 먼저 제한하고 위치 정보 등 원본 메타데이터 없이 다시 저장한다.
    private static byte[] thumbnail(byte[] bytes) {
        if (bytes.length == 0 || bytes.length > MAX_BYTES) {
            throw new BusinessException(CommonErrorCode.INVALID_INPUT);
        }
        var reader = ImageIO.getImageReadersByFormatName("JPEG").next();
        try (var image = new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(image, true, true);
            int width = reader.getWidth(0);
            if (width < 1 || width > 512 || reader.getHeight(0) != width) {
                throw new BusinessException(CommonErrorCode.INVALID_INPUT);
            }
            var output = new ByteArrayOutputStream();
            if (!ImageIO.write(reader.read(0), "jpeg", output) || output.size() > MAX_BYTES) {
                throw new BusinessException(CommonErrorCode.INVALID_INPUT);
            }
            return output.toByteArray();
        } catch (IOException | IllegalArgumentException e) {
            throw new BusinessException(CommonErrorCode.INVALID_INPUT);
        } finally {
            reader.dispose();
        }
    }
}
